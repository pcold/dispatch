package dev.pmcb.dispatch.state

import dev.pmcb.dispatch.FakeLinear
import dev.pmcb.dispatch.Linear
import dev.pmcb.dispatch.LinearComment
import dev.pmcb.dispatch.Secret
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.FIX
import dev.pmcb.dispatch.github.FakeGitHub
import dev.pmcb.dispatch.github.FakePulls
import dev.pmcb.dispatch.github.Findings
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.OWN_STATUS
import dev.pmcb.dispatch.github.checks
import dev.pmcb.dispatch.github.comment
import dev.pmcb.dispatch.github.engine
import dev.pmcb.dispatch.github.known
import dev.pmcb.dispatch.github.link
import dev.pmcb.dispatch.github.listPage
import dev.pmcb.dispatch.github.missing
import dev.pmcb.dispatch.github.nodes
import dev.pmcb.dispatch.github.own
import dev.pmcb.dispatch.github.page
import dev.pmcb.dispatch.github.pullRequest
import dev.pmcb.dispatch.github.review
import dev.pmcb.dispatch.github.status
import dev.pmcb.dispatch.http.HttpAnswer
import dev.pmcb.dispatch.process.Outcome
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory

private const val TICKET = "ABC-1"
private val held = Hold(head = null, isHeld = true)
private val parked = Parked(HEAD, "awaiting-human", "Which key, A or ghp_secret1?", inputs = null)

internal class StoreTest {
    val linear = FakeLinear()
    val onPulls = mutableMapOf<Int, MutableList<String>>()
    val others = mutableListOf<String>()
    var unmerged = listOf(7)
    val statuses = mutableListOf<List<String>>()
    val gitHub = FakeGitHub { answer(it) }
    val lock: Path = createTempDirectory("dispatch-test").resolve("records.lock")
    val store = storeWith(Secret("lin_secret"))
    val withoutKey = storeWith(key = null)

    init {
        listOf(lock.parent, lock).forEach { it.toFile().deleteOnExit() }
        linear.issues[TICKET] = "started"
    }

    fun storeWith(key: Secret?, lock: Path = this.lock) =
        StateStore(gitHub.reader(), gitHub.writer(), Linear(linear, key) {}, lock)

    fun answer(words: List<String>, body: String = gitHub.runner.commands.last().input): Outcome {
        val path = words[2]
        when {
            path == "view" -> {
                val own =
                    onPulls[words[3].toInt()].orEmpty().mapIndexed {
                        index,
                        text,
                        ->
                        own(text, idOf(words[3], index))
                    }
                return Outcome(0, comments(*(own + others).toTypedArray()))
            }
            path == "graphql" && words.any { it.startsWith("pr=") } -> return Outcome(0, page())
            path == "graphql" -> return listed()
            "/statuses/" in path -> statuses += words.drop(2)
            body.length > 65_536 -> return Outcome(1, errors = "Body is too long")
            "PATCH" in words -> {
                val id = path.substringAfterLast('/').toInt()
                val comments = onPulls.getValue(id / 1000)
                if (comments[id % 1000] == body) return Outcome(1, errors = "Nothing to edit")
                comments[id % 1000] = body
            }
            else ->
                onPulls.getOrPut(path.removeSuffix("/comments").substringAfterLast('/').toInt(), ::mutableListOf) +=
                    body
        }
        return Outcome(0)
    }

    private fun listed() = Outcome(0, listPage(*unmerged.map { FakePulls().pull(it).listed() }.toTypedArray()))

    private fun idOf(pull: String, index: Int) = "issuecomment-${pull.toInt() * 1000 + index}"

    fun read(vararg pulls: Int) = store.read(TICKET, pulls.toList()).known()

    fun recordsOf(pull: Int) = onPulls[pull].orEmpty().sumOf { body -> body.lines().count { it.startsWith("{") } }

    fun write(vararg records: StateRecord, pulls: List<Int> = listOf(7)) =
        store.write(TICKET, pulls, records.toList())
}

@Suppress("CaughtExceptionLogging") // -- the exception is the answer
private fun isLocked(lock: Path): Boolean =
    try {
        FileChannel.open(lock, StandardOpenOption.WRITE).use { it.tryLock().release() }
        false
    } catch (_: OverlappingFileLockException) {
        true
    }

private fun comments(vararg comments: String) = """{"comments":[${comments.joinToString(",")}]}"""

private fun shown(state: TicketState, own: String?): List<List<String>> {
    val status = own?.let { """{"context":$it}""" } ?: "null"
    val commits = checks().replace("\"oid\"", "\"status\":$status,\"oid\"")
    return StoreTest().apply { store.show(pullRequest("commits" to commits), state).known() }.statuses
}

private fun posted(state: String, description: String) =
    listOf(
        "repos/example-owner/example-repo/statuses/$HEAD", "--silent", "-X", "POST",
        "-f", "context=$OWN_STATUS", "-f", "state=$state", "-f", "description=$description",
    )

class StateStoreSpec : FunSpec({
    test("records are kept on the pull request and a later tick reads them") {
        StoreTest().run {
            val written = write(held, parked).known()
            read(7) shouldBe written
            written.parked?.detail shouldBe "Which key, A or [redacted]?"
            onPulls.getValue(7) shouldHaveSize 1
            linear.comments.shouldBeEmpty()
        }
    }

    test("a repeated write adds nothing") {
        StoreTest().run {
            repeat(3) { write(held, parked, localReview(HEAD, 1)) }
            recordsOf(7) shouldBe 3
            repeat(3) { write(ReviewReset(HEAD)) }
            recordsOf(7) shouldBe 4
            write(Hold(head = null, isHeld = false))
            write(held)
            recordsOf(7) shouldBe 6
            read(7).isHeld shouldBe true
        }
    }

    test("a ticket without a pull request keeps its records on its Linear issue") {
        StoreTest().run {
            write(held, pulls = emptyList()).known().isHeld shouldBe true
            write(held, pulls = emptyList())
            linear.comments.map { it.issue } shouldBe listOf(TICKET)
            onPulls.keys.shouldBeEmpty()
            read().isHeld shouldBe true
            write(held).known().isHeld shouldBe true
            onPulls.keys.shouldBeEmpty()
        }
    }

    test("the newest pull request gets the records and wins over the issue and the older ones") {
        StoreTest().run {
            write(Attempt(null, 1, isAskedForEdgeCases = false), pulls = emptyList())
            write(Attempt(HEAD, 2, isAskedForEdgeCases = false), ciReview(7, 1, HEAD, 3))
            unmerged = listOf(8, 7)
            write(Attempt(FIX, 3, isAskedForEdgeCases = true), ciReview(8, 1, FIX, 2), pulls = listOf(8, 7))
            onPulls.mapValues { it.value.size } shouldBe mapOf(7 to 1, 8 to 1)
            read(8, 7).attempt?.number shouldBe 3
            read(7, 8).reviews.map { it.defects }.shouldContainExactly(3, 2)
        }
    }

    test("only the comments of the account of the engine are records") {
        StoreTest().run {
            val body = commentOf(listOf(held))
            others += listOf(comment(body), comment(body, login = null), own("🤖 dispatch: x"))
            linear.comments += LinearComment(TICKET, body, isMine = false)
            linear.comments += LinearComment(TICKET, body, isMine = null)
            read(7) shouldBe TicketState()
        }
    }

    test("the records of every page of an issue count") {
        StoreTest().run {
            repeat(120) { write(Resumes(null, it), pulls = emptyList()) }
            read().resumes?.count shouldBe 119
        }
    }

    test("the records of a pull request are in one comment until it is full") {
        StoreTest().run {
            repeat(20) { write(Resumes(null, it)) }
            onPulls.getValue(7) shouldHaveSize 1
            val long = List(30) { ciReview(7, it, HEAD, defects = it).copy(text = "x".repeat(20_000)) }
            write(*long.toTypedArray()).known() shouldBe read(7)
            write(held)
            onPulls.getValue(7) shouldHaveSize 3
            read(7).run { Triple(reviews.size, resumes?.count, isHeld) } shouldBe Triple(30, 19, true)
        }
        StoreTest().run {
            unmerged = emptyList()
            val long = List(30) { ciReview(7, it, HEAD, defects = it).copy(text = "x".repeat(20_000)) }
            write(*long.toTypedArray(), Resumes(null, 1), pulls = emptyList()).known().reviews shouldHaveSize 30
        }
    }

    test("two writes at the same time keep both records") {
        StoreTest().run {
            write(held)
            val second = storeWith(key = null)
            val other = thread(start = false) { second.write(TICKET, listOf(7), listOf(Resumes(null, 2))) }
            gitHub.answer = { words ->
                val body = gitHub.runner.commands.last().input
                if ("PATCH" in words && other.state == Thread.State.NEW) {
                    other.start()
                    other.join(200)
                }
                answer(words, body)
            }
            write(localReview(HEAD, 1)).known()
            other.join()
            read(7).run { Triple(isHeld, resumes?.count, reviews.size) } shouldBe Triple(true, 2, 1)
            recordsOf(7) shouldBe 3
        }
    }

    test("a write holds the lock file from its read to its edit") {
        StoreTest().run {
            write(held)
            val locked = mutableMapOf<String, Boolean>()
            gitHub.answer = { words ->
                locked[words[2]] = isLocked(lock)
                answer(words)
            }
            write(Resumes(null, 1)).known()
            locked.values.shouldContainExactly(true, true)
            isLocked(lock) shouldBe false
        }
    }

    test("a write without a lock file is refused") {
        StoreTest().run {
            val unlocked = storeWith(key = null, lock.resolveSibling("none/records.lock"))
            unlocked.write(TICKET, listOf(7), listOf(held)).missing() shouldContain "cannot write the records"
            gitHub.calls.shouldBeEmpty()
        }
    }

    test("a long text of any language is no argument of gh") {
        StoreTest().run {
            val long = List(20) { ciReview(7, it, HEAD, defects = it).copy(text = "記".repeat(5_000)) }
            long.forEach { write(it).known() }
            read(7).reviews shouldBe long
            gitHub.calls.flatten().maxOf { it.length } shouldBeLessThan 1_000
            gitHub.calls.filter { "POST" in it || "PATCH" in it }.forEach {
                it.takeLast(2) shouldBe
                    listOf("-F", "body=@-")
            }
        }
    }

    test("a damaged comment gets no new records and is damaged until it is repaired") {
        StoreTest().run {
            write(held)
            val intact = onPulls.getValue(7).single()
            onPulls.getValue(7)[0] = intact.dropLast(9)
            write(Resumes(null, 1)).known().damaged shouldHaveSize 1
            onPulls.getValue(7) shouldHaveSize 2
            read(7).run { Triple(damaged.size, isHeld, resumes?.count) } shouldBe Triple(1, false, 1)
            onPulls.getValue(7)[0] = intact
            read(7).run { Triple(damaged.size, isHeld, resumes?.count) } shouldBe Triple(0, true, 1)
        }
    }

    test("every kind of record is written once more after damage") {
        everyKind.forEach { record ->
            StoreTest().run {
                onPulls[7] = mutableListOf(recordComment(record.toLine(), "x"))
                repeat(3) { write(record).known().damaged shouldHaveSize 1 }
                onPulls.getValue(7).drop(1) shouldBe listOf(commentOf(listOf(record)))
            }
        }
    }

    test("damage on an issue does not repeat its later records") {
        StoreTest().run {
            write(held, pulls = emptyList())
            linear.comments[0] = linear.comments[0].let { it.copy(body = it.body + "\nx") }
            repeat(3) {
                write(held, pulls = emptyList())
                write(parked, pulls = emptyList())
            }
            linear.comments shouldHaveSize 3
        }
    }

    test("a record wins over an older one that was damaged when it was written") {
        StoreTest().run {
            write(ReviewReset(HEAD), held, localReview(HEAD, 2), Hold(head = null, isHeld = false))
            val intact = onPulls.getValue(7).single()
            onPulls.getValue(7)[0] = intact.replace("\"review\"", "x").replace("false}", "x")
            write(ReviewReset(HEAD), held).known().damaged shouldHaveSize 1
            onPulls.getValue(7)[0] = intact
            read(7).run { listOf(damaged.size, reviews.size, pastReviews.size) } shouldBe listOf(0, 0, 1)
            read(7).isHeld shouldBe true
        }
    }

    test("a reset goes to the pull requests with reviews and the other records stay with the ones of the caller") {
        StoreTest().run {
            write(localReview(HEAD, 1))
            store.write(TICKET, listOf(5), listOf(parked, ReviewReset(HEAD), held)).known().isHeld shouldBe true
            onPulls.getValue(5) shouldBe listOf(commentOf(listOf(parked, held)))
            onPulls.getValue(7) shouldBe listOf(commentOf(listOf(localReview(HEAD, 1), ReviewReset(HEAD))))
            linear.comments.shouldBeEmpty()
        }
    }

    listOf(ReviewReset(HEAD), CleanedUp(head = null)).forEach { end ->
        test("${end::class.simpleName} without a key is refused, because it cannot reach the reviews on the issue") {
            StoreTest().run {
                write(localReview(HEAD, 1))
                withoutKey.write(TICKET, listOf(7), listOf(parked, end)).missing() shouldBe
                    "a reset or a cleanup needs LINEAR_API_KEY"
                onPulls.getValue(7) shouldBe listOf(commentOf(listOf(localReview(HEAD, 1))))
            }
        }
    }

    test("a hold that is damaged after a later reset is reported") {
        StoreTest().run {
            write(held, pulls = emptyList())
            write(ReviewReset(HEAD)).known().run { damaged.size to isHeld } shouldBe (0 to true)
            linear.comments[0] = linear.comments[0].let { it.copy(body = it.body.replace("true", "tru")) }
            read(7).run { damaged.size to isHeld } shouldBe (1 to false)
            linear.comments.clear()
            read(7).damaged.shouldBeEmpty()
        }
    }

    test("a ticket without a key or an issue of Linear has records only on its pull request") {
        StoreTest().run {
            write(held)
            store.read("ABC-2", listOf(7)).known().isHeld shouldBe true
            withoutKey.read(TICKET, listOf(7)).known().isHeld shouldBe true
            withoutKey.read(TICKET, emptyList()).known() shouldBe TicketState()
            withoutKey.write(TICKET, emptyList(), listOf(held)).missing() shouldBe
                "Linear gave no answer"
            store.write("ABC-2", emptyList(), listOf(held)).missing() shouldBe "Entity not found: Issue"
        }
    }

    test("no answer from GitHub or Linear is no state") {
        StoreTest().run {
            listOf("", "{}", """{"comments":null}""", """{"comments":[{}]}""").forEach {
                gitHub.answer = { _ -> Outcome(0, it) }
                store.read(TICKET, listOf(7)).missing()
            }
            gitHub.answer = { Outcome(1, errors = "HTTP 502\n") }
            store.read(TICKET, listOf(7)).missing() shouldBe "HTTP 502"
            store.write(TICKET, listOf(7), listOf(held)).missing() shouldBe "HTTP 502"
            linear.fixedAnswers += HttpAnswer(200, """{"errors":[{"message":"Internal error"}]}""")
            store.read(TICKET, emptyList()).missing() shouldBe "Internal error"
            linear.disconnected = IOException("no network")
            store.read(TICKET, emptyList()).missing() shouldBe "Linear gave no answer"
        }
    }

    test("a record does not answer a finding or a comment that it mentions") {
        val finding = review("**NIT** No.", id = "issuecomment-12")
        val question = comment("Why?", id = "issuecomment-13")
        val text = "${link("issuecomment-12")} ${link("issuecomment-13")} ${FIX.take(7)}"
        val record = commentOf(listOf(localReview(HEAD, 1).copy(text = text)))

        fun gate(answer: String) =
            Findings(pullRequest("comments" to nodes(finding, question, answer)), listOf("NIT"), defersNits = false)
        gate(own(record)).run {
            all.single().isAddressed shouldBe false
            unanswered.map { it.url }.shouldContainExactly(link("issuecomment-13"))
        }
        gate(engine(text)).run { all.single().isAddressed to unanswered.size } shouldBe (true to 0)
    }

    test("the commit status shows why a ticket is parked") {
        val note = "awaiting-human: Which key, A or [redacted]?"
        val state = TicketState() + parked
        shown(state, own = null) shouldBe listOf(posted("failure", note))
        shown(state, status(OWN_STATUS, "SUCCESS", note)) shouldBe listOf(posted("failure", note))
        shown(state, status(OWN_STATUS, "FAILURE", "other")) shouldBe listOf(posted("failure", note))
        shown(state, status(OWN_STATUS, "FAILURE", description = null)) shouldBe listOf(posted("failure", note))
        shown(state, status(OWN_STATUS, "FAILURE", note)).shouldBeEmpty()
    }

    test("the commit status is one short line") {
        shown(TicketState() + parked.copy(rule = "review-cap", detail = ""), own = null) shouldBe
            listOf(posted("failure", "review-cap"))
        shown(TicketState() + parked.copy(rule = "x", detail = "a\r\n\u0000 b"), own = null) shouldBe
            listOf(posted("failure", "x: a b"))
        shown(TicketState() + parked.copy(rule = "x", detail = "a".repeat(136) + " b"), own = null) shouldBe
            listOf(posted("failure", "x: ${"a".repeat(136)}"))
    }

    test("only a failure ends when the ticket is not parked") {
        val unparked = TicketState() + parked + Unparked(HEAD, ParkInput.BASE)
        listOf(TicketState(), unparked).forEach { state ->
            shown(state, status(OWN_STATUS, "FAILURE", "x")) shouldBe listOf(posted("success", "not parked"))
            shown(state, status(OWN_STATUS, "SUCCESS", "x")).shouldBeEmpty()
            shown(state, own = null).shouldBeEmpty()
            shown(state, own = "null").shouldBeEmpty()
        }
    }

    test("a commit status that GitHub refuses is reported") {
        StoreTest().run {
            gitHub.answer = { Outcome(1) }
            store.show(pullRequest(), TicketState() + parked) shouldBe Answer.Missing("gh gave no reason")
        }
    }
})
