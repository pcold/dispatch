package dev.pmcb.dispatch.state

import dev.pmcb.dispatch.OwnComment
import dev.pmcb.dispatch.github.CommentAnchor
import dev.pmcb.dispatch.github.FIX
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.RECORD_HEADER
import dev.pmcb.dispatch.github.anchorOf
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlin.time.Instant

private const val URL = "https://github.com/o/r/pull/7#issuecomment-1"
private val noon = Instant.parse("2026-01-02T12:00:00.123Z")
private val inputs = ParkInputs(FIX, label = noon, comment = null, ready = noon, approval = null, resolvedThreads = 2)

internal fun localReview(head: String, defects: Int) =
    Review(head, ci = null, defects = defects, isRepeated = false, text = "")

internal fun ciReview(pullRequest: Int, number: Int, head: String, defects: Int) =
    Review(head, CiNumber(pullRequest, number), defects, isRepeated = false, text = "")

private val waiting =
    EventBody("ABC-1-stuck-9", 1_767_323_045, EventType.STUCK, "ABC-1", pr = "", sha = "", note = "\"x\"\n")

internal val everyKind: List<StateRecord> =
    listOf(
        CleanedUp(head = null),
        localReview(HEAD, defects = 0),
        localReview(HEAD, defects = 1).copy(at = noon, verdict = "BLOCK", model = "opus"),
        Review(HEAD, CiNumber(7, 2), defects = 3, isRepeated = true, text = "- a.sh:5: \"x\"\n```\n{}\n$RECORD_HEADER"),
        localReview(HEAD, defects = 2)
            .copy(found = listOf(Defect("a.sh:5", CommentAnchor("discussion_r1"), isRepeated = true), Defect(null))),
        ReviewStart(HEAD),
        ReviewReset(HEAD),
        Round(HEAD, RoundKind.FIX, number = 1, isForCommentsOnly = true),
        Round(HEAD, RoundKind.CONFLICT, number = 2, isForCommentsOnly = false, listOf(CommentAnchor("discussion_r1"))),
        Resumes(head = null, count = 0),
        Attempt(HEAD, number = 4, isAskedForEdgeCases = true),
        Parked(HEAD, "awaiting-human", "Which key, \u0000 <!-- 🤖 --> or @b?", inputs),
        Parked(head = null, rule = "review-cap", detail = "", inputs = null),
        Parked(HEAD, "blocked-by:ABC-3", detail = "", inputs, blocker = "ABC-2"),
        Hold(head = null, isHeld = true),
        ReadyMark(HEAD, 7, previous = noon),
        Reported(HEAD, 7, ReportStage.IN_REVIEW),
        SentEvent(HEAD, "ABC-1-ready-$HEAD", isSent = true),
        SentEvent(head = null, "ABC-1-stuck-9", isSent = false, waiting, retryAt = 1_767_323_045),
    ) + ParkInput.entries.map { Unparked(HEAD, it) } + Unparked(HEAD, ParkInput.BLOCKER, listOf("ABC-2", "ABC-3"))

internal fun commentOf(records: List<StateRecord>) = commentsOf(records).single()

internal fun recordComment(vararg lines: String) = "$RECORD_HEADER\n\n```json\n${lines.joinToString("\n")}\n```"

private fun read(vararg bodies: String) = bodies.fold(TicketState()) { state, body -> state + OwnComment(URL, body) }

private const val HELD = """{"kind":"hold","head":null,"isHeld":true}"""
private const val RELEASED = """{"kind":"hold","head":null,"isHeld":false}"""

private fun kindsOf(type: Class<*>): List<Class<*>> = type.permittedSubclasses?.flatMap(::kindsOf) ?: listOf(type)

class StateRecordSpec : FunSpec({
    test("a review that was written without a time, a verdict and a model is read") {
        recordOf("""{"kind":"review","head":"$HEAD","ci":null,"defects":2,"isRepeated":false,"text":""}""") shouldBe
            localReview(HEAD, defects = 2)
    }

    test("every kind of record is the same after it is written and read") {
        everyKind.map { it.javaClass }.toSet() shouldBe kindsOf(StateRecord::class.java).toSet()
        everyKind.forEach { record ->
            withClue(record) {
                recordOf(record.toLine()) shouldBe record
                record.toLine().lines().size shouldBe 1
                read(commentOf(listOf(record))) shouldBe TicketState() + record
            }
        }
    }

    test("one comment can have several records") {
        read(commentOf(everyKind)) shouldBe everyKind.fold(TicketState(), TicketState::plus)
    }

    test("a comment without the header is no record") {
        listOf("", "🤖 dispatch: Fixed in aaaaaaa: x", "x\n${recordComment(HELD)}", HELD).forEach {
            read(it) shouldBe TicketState()
        }
    }

    test("a comment that lost its records is damaged") {
        listOf(RECORD_HEADER, "$RECORD_HEADER\n", recordComment(), recordComment("", " ")).forEach {
            read(it).damaged.shouldContainExactly(URL)
        }
    }

    test("line breaks of Windows and another code fence do not matter") {
        val bodies = listOf(recordComment(HELD).replace("\n", "\r\n"), "$RECORD_HEADER\n```\n\n$HELD\n\n```\n")
        bodies.forEach { read(it) shouldBe TicketState() + Hold(null, isHeld = true) }
    }

    test("a line that cannot be read is damaged and the others count") {
        val lines =
            listOf(
                "null", "[]", "{}", "{", "text", HELD.dropLast(1), HELD + "x",
                """{"kind":"hold","isHeld":true}""",
                """{"kind":"hold","head":null,"isHeld":null}""",
                """{"kind":"hold","head":null,"isHeld":"maybe"}""",
                """{"head":null,"isHeld":true}""",
                """{"kind":"later","head":null}""",
                """{"kind":"unparked","head":null,"input":"later"}""",
                """{"kind":"ready","head":null,"at":"noon","isByPerson":true}""",
                """{"kind":"resumes","head":null,"count":99999999999}""",
            )
        lines.forEach { line ->
            withClue(line) {
                recordOf(line).shouldBeNull()
                val state = read(recordComment(line, HELD))
                state.damaged.shouldContainExactly(URL)
                state.isHeld shouldBe true
            }
        }
    }

    test("a field that a newer engine added does not matter") {
        recordOf("""{"kind":"hold","head":null,"isHeld":true,"later":{"a":[1]}}""") shouldBe Hold(null, isHeld = true)
    }

    test("a review without its DEFECTs is read as one that lists none") {
        val line = """{"kind":"review","head":"$HEAD","ci":null,"defects":2,"isRepeated":false,"text":""}"""
        recordOf(line) shouldBe localReview(HEAD, defects = 2)
    }

    test("a round without its comments is read as one that had none") {
        val line = """{"kind":"round","head":"$HEAD","of":"FIX","number":1,"isForCommentsOnly":true}"""
        recordOf(line) shouldBe Round(HEAD, RoundKind.FIX, 1, isForCommentsOnly = true)
    }

    test("a park and its end without the fields about blockers are read") {
        recordOf("""{"kind":"parked","head":null,"rule":"size-limit","detail":"","inputs":null}""") shouldBe
            Parked(head = null, "size-limit", detail = "", inputs = null, blocker = null)
        recordOf("""{"kind":"unparked","head":null,"input":"BLOCKER"}""") shouldBe
            Unparked(head = null, ParkInput.BLOCKER, finished = emptyList())
    }

    test("finished blockers add up until the cleanup") {
        val first = TicketState() + Unparked(HEAD, ParkInput.BLOCKER, listOf("ABC-2"))
        val second = first + Parked(HEAD, "nit-hold", "", inputs) + Unparked(HEAD, ParkInput.BLOCKER, listOf("ABC-3"))
        second.finishedBlockers shouldBe setOf("ABC-2", "ABC-3")
        (second + CleanedUp(HEAD)).finishedBlockers.shouldBeEmpty()
    }

    test("the new input is named until a session reports ready or parks") {
        val parked = TicketState() + Parked(HEAD, "awaiting-human", "Which\n key?", inputs)
        parked.newInput.shouldBeNull()
        val unparked = parked + Unparked(HEAD, ParkInput.COMMENTS)
        val note = "This ticket was parked: awaiting-human: Which key?. Since then there is a new input: comments."
        unparked.newInput shouldBe note
        (unparked + Attempt(HEAD, 2, isAskedForEdgeCases = false) + Resumes(HEAD, 1)).newInput shouldBe note
        (unparked + Reported(HEAD, 7, ReportStage.DONE)).newInput.shouldBeNull()
        (unparked + Parked(HEAD, "nit-hold", "", inputs)).newInput.shouldBeNull()
        (unparked + CleanedUp(HEAD)).newInput.shouldBeNull()
    }

    test("tokens are redacted in every text of a record") {
        val tokens = listOf("ghp_secret1", "gho_a-b_c", "github_pat_11AB_c", "sk-ant-oat01-x_y")
        tokens.forEach { token ->
            val records =
                listOf(
                    Parked(HEAD, "blocked-by:$token", "A or $token?", inputs = null),
                    localReview(HEAD, defects = 1).copy(text = "x\n$token\n$token"),
                    localReview(HEAD, defects = 1).copy(found = listOf(Defect("$token:5"))),
                    SentEvent(head = null, id = token, isSent = true),
                )
            records.forEach { it.toLine() shouldNotContain token }
            recordOf(records.first().toLine()) shouldBe
                Parked(HEAD, "blocked-by:[redacted]", "A or [redacted]?", inputs = null)
        }
    }

    test("every identifier is the same after it is written and read") {
        val body = EventBody("ABC-1-ready-7-$HEAD", 1, EventType.READY, "ABC-1", pr = "7", sha = HEAD, note = "")
        val anchors =
            listOf("issuecomment-8", "discussion_r1", "pullrequestreview-5")
                .map { anchorOf("https://github.com/o/flight_tracker/pull/7#$it") }
        anchors.map { it.text }.shouldContainExactly("issuecomment-8", "discussion_r1", "pullrequestreview-5")
        listOf(
            ciReview(7, 2, HEAD, defects = 3).copy(found = anchors.map { Defect("a.sh:5", it) }),
            Round(HEAD, RoundKind.FIX, 1, isForCommentsOnly = true, anchors),
            Parked(HEAD, "blocked-by:ABC-2", "", inputs),
            SentEvent(HEAD, body.id, isSent = false, body),
            SentEvent(HEAD, "ABC-1-parked-4-1767323045", isSent = true),
        ).forEach { withClue(it) { recordOf(it.toLine()) shouldBe it } }
    }

    test("a comment is recorded as a plain text") {
        val found = listOf(Defect("a.sh:5", CommentAnchor("discussion_r1")))
        localReview(HEAD, defects = 1).copy(found = found).toLine() shouldContain
            """{"place":"a.sh:5","comment":"discussion_r1"}"""
    }

    test("only the anchor of a comment is the identity of one") {
        val token = "ghp_secret1"
        listOf("", "x", token, "issuecomment-", "issuecomment-8 $token", "$token-8", "discussion_r8#").forEach {
            withClue(it) {
                shouldThrow<IllegalArgumentException> { CommentAnchor(it) }
                val line = Round(HEAD, RoundKind.FIX, 1, isForCommentsOnly = true, listOf(anchorOf("#issuecomment-8")))
                recordOf(line.toLine().replace("issuecomment-8", it)).shouldBeNull()
            }
        }
    }

    test("a text that only looks a little like a token stays") {
        listOf("ghp_", "ghp secret", "sk-ant", "github_pat", "").forEach { publicText(it, limit = 99) shouldBe it }
    }

    test("a long text is cut and a cut text stays the same") {
        val units = listOf("x", "🤖", "\u0000").map { "x" + it.repeat(20_000) }
        (units + "ghp_${"x".repeat(20_000)}").forEach {
            val line = localReview(HEAD, defects = 1).copy(text = it).toLine()
            (line.length < 65_000) shouldBe true
            recordOf(line)?.toLine() shouldBe line
        }
        val longest = Parked(HEAD, "\u0000".repeat(20_000), "\u0000".repeat(20_000), inputs)
        (commentOf(listOf(longest)).length < 65_536) shouldBe true
    }

    test("only texts that do not fit together are cut, each to the same length") {
        publicLines(emptyList()) shouldBe ""
        listOf(listOf("a", "b"), listOf("x".repeat(4_000), "y".repeat(999))).forEach {
            publicLines(it) shouldBe it.joinToString("\n")
        }
        publicLines(listOf("x".repeat(4_000), "y".repeat(1_000))) shouldBe "${"x".repeat(2_499)}\n${"y".repeat(1_000)}"
        publicLines(listOf("sk-ant-${"x".repeat(5_000)}", "y")) shouldBe "[redacted]\ny"
        val many = publicLines(List(7) { "$it${"\u0000".repeat(5_000)}" })
        many.lines().map { it.first() }.joinToString("") shouldBe "0123456"
        publicText(many, limit = 5_000) shouldBe many
    }

    test("the newest record of a kind wins") {
        read(recordComment(HELD), recordComment(RELEASED)).isHeld shouldBe false
        read(recordComment(HELD, RELEASED), recordComment(HELD)).isHeld shouldBe true
        read().isHeld shouldBe false
    }

    test("the newest review of a head or of a number wins and keeps its place") {
        val first = listOf(localReview(HEAD, 3), ciReview(7, 1, HEAD, 2), localReview(FIX, 1))
        val state = (first + localReview(HEAD, 0) + ciReview(7, 1, HEAD, 5)).fold(TicketState(), TicketState::plus)
        state.reviews.map { it.defects }.shouldContainExactly(0, 5, 1)
    }

    test("the reviews of a replaced pull request count from one again") {
        val reviews = List(3) { ciReview(7, it + 1, "$it", defects = 9 - it) } + ciReview(8, 1, HEAD, defects = 2)
        val state = reviews.fold(TicketState(), TicketState::plus)
        state.reviews.map { it.defects }.shouldContainExactly(9, 8, 7, 2)
    }

    test("reviews before a reset do not count") {
        val before = TicketState() + localReview(HEAD, 2) + ciReview(7, 1, HEAD, 2)
        val reset = before + ReviewReset(HEAD)
        reset.reviews.shouldBeEmpty()
        reset.pastReviews shouldBe before.reviews
        (reset + ReviewReset(HEAD)) shouldBe reset
        (reset + ciReview(7, 1, HEAD, 2)) shouldBe reset
        (reset + localReview(HEAD, 2)).reviews.shouldContainExactly(localReview(HEAD, 2))
        (reset + ciReview(7, 2, HEAD, 1) + ReviewReset(HEAD)).pastReviews.size shouldBe 3
    }

    test("a reset ends no damage") {
        val reset = ReviewReset(HEAD).toLine()
        read(recordComment("x"), recordComment(reset)).damaged.shouldContainExactly(URL)
        read(recordComment("x", reset)).damaged.shouldContainExactly(URL)
        read(recordComment(reset, "x")).damaged.shouldContainExactly(URL)
    }

    test("a head has had a round unless it was only for comments") {
        val state =
            TicketState() + Round(HEAD, RoundKind.FIX, 1, isForCommentsOnly = false) +
                Round(FIX, RoundKind.FIX, 2, isForCommentsOnly = true)
        state.hadRound(RoundKind.FIX, HEAD) shouldBe true
        state.hadRound(RoundKind.FIX, FIX) shouldBe false
        state.hadRound(RoundKind.CONFLICT, HEAD) shouldBe false
        state.rounds.size shouldBe 2
    }

    test("a round and an unpark are queued until the next attempt") {
        val attempt = Attempt(HEAD, 1, isAskedForEdgeCases = false)
        val round = Round(HEAD, RoundKind.FIX, 1, isForCommentsOnly = false)
        val unpark = Unparked(HEAD, ParkInput.LABELS)
        val queued = TicketState() + attempt + round + unpark
        queued.queuedRound shouldBe round
        queued.queuedUnpark shouldBe unpark
        queued.withoutQueuedRound().rounds.shouldBeEmpty()
        val started = queued + attempt.copy(number = 2)
        started.queuedRound.shouldBeNull()
        started.queuedUnpark.shouldBeNull()
        started.withoutQueuedRound().rounds shouldBe listOf(round)
        (TicketState() + round).queuedRound.shouldBeNull()
        (queued + Parked(HEAD, "review-cap", "", inputs)).queuedUnpark.shouldBeNull()
    }

    test("a ticket is parked until it is unparked") {
        val park = Parked(HEAD, "review-cap", "", inputs)
        val unparked = TicketState() + park + Unparked(HEAD, ParkInput.LABELS)
        unparked.parked.shouldBeNull()
        unparked.lastPark shouldBe park
        (unparked + park).parked shouldBe park
        (unparked + park).unpark.shouldBeNull()
    }

    test("an event that was not accepted is not sent") {
        val sent = TicketState() + SentEvent(HEAD, "a", isSent = true) + SentEvent(HEAD, "b", isSent = true)
        sent.wasSent("a") shouldBe true
        sent.wasSent("c") shouldBe false
        val refused = sent + SentEvent(HEAD, "a", isSent = false)
        refused.wasSent("a") shouldBe false
        refused.wasSent("b") shouldBe true
    }

    test("a record without a body is not waiting") {
        val line = """{"kind":"event","head":null,"id":"ABC-1-stuck-9","isSent":false}"""
        val withdrawn = SentEvent(head = null, "ABC-1-stuck-9", isSent = false)
        recordOf(line) shouldBe withdrawn
        withdrawn.toLine() shouldBe line
        withdrawn.isWaiting shouldBe false
        withdrawn.copy(body = waiting).isWaiting shouldBe true
        withdrawn.copy(body = waiting, isSent = true).isWaiting shouldBe false
    }

    test("a waiting event that cannot be read is damaged") {
        val line = SentEvent(head = null, "ABC-1-stuck-9", isSent = false, waiting).toLine()
        listOf("\"event\":\"stuck\"" to "\"event\":\"later\"", "\"time\":1767323045," to "").forEach { (old, new) ->
            line shouldContain old
            read(recordComment(line.replace(old, new))).damaged.shouldContainExactly(URL)
        }
    }
})
