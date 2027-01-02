package dev.pmcb.dispatch.state

import dev.pmcb.dispatch.FakeLinear
import dev.pmcb.dispatch.Linear
import dev.pmcb.dispatch.Secret
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.CommentAnchor
import dev.pmcb.dispatch.github.EARLY
import dev.pmcb.dispatch.github.FIX
import dev.pmcb.dispatch.github.FakeGitHub
import dev.pmcb.dispatch.github.FakePull
import dev.pmcb.dispatch.github.FakePulls
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.TICKET_BRANCH
import dev.pmcb.dispatch.github.comment
import dev.pmcb.dispatch.github.known
import dev.pmcb.dispatch.github.missing
import dev.pmcb.dispatch.github.own
import dev.pmcb.dispatch.github.review
import dev.pmcb.dispatch.github.summaryOf
import dev.pmcb.dispatch.github.thread
import dev.pmcb.dispatch.process.Outcome
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import java.nio.file.Path
import kotlin.io.path.createTempDirectory

private const val TICKET = "ABC-1"
private const val UNREADABLE = "the summary of the review cannot be read: "

private class ReviewTest {
    val gitHub = FakePulls()
    val pull: FakePull = gitHub.pull(7)
    val fake: FakeGitHub = FakeGitHub { gitHub.answer(it, bodyOfLast()) }
    private val linear = FakeLinear().also { it.issues[TICKET] = "started" }
    private val lock: Path = createTempDirectory("dispatch-test").resolve("records.lock")
    val store = StateStore(fake.reader(), fake.writer(), Linear(linear, Secret("lin_secret")) {}, lock)

    init {
        listOf(lock.parent, lock).forEach { it.toFile().deleteOnExit() }
    }

    private fun bodyOfLast() = fake.runner.commands.last().input

    fun update(): Answer<ReviewHistory> = store.reviewsOf(TICKET, isRecording = true)

    fun state() = store.read(TICKET, gitHub.pulls.map { it.number }).known()

    fun updated(summary: String, startsAgain: Boolean = false): List<Review> {
        gitHub.summary(pull, summary, startsAgain = startsAgain)
        return update().known().reviews
    }

    fun renameRepository() {
        val address = "\"url\":\"https://github.com"
        val renamed = { text: String -> text.replace("$address/o/r/", "$address/new/name/") }
        pull.comments.replaceAll { (id, comment) -> id to renamed(comment) }
        pull.threads.replaceAll(renamed)
    }

    fun write(vararg records: StateRecord) = store.write(TICKET, listOf(7), records.toList()).known()
}

private fun reviewTest(test: ReviewTest.() -> Unit) = ReviewTest().test()

class CiReviewsSpec : FunSpec({
    test("a pull request without a finished review has none") {
        reviewTest {
            update().known().reviews.shouldBeEmpty()
            val marker = "<!-- claude-review -->"
            listOf(marker, "$marker\n**Review running** at `0123456`", "$marker\n**Review incomplete** at `0123456`")
                .forEach { updated(it).shouldBeEmpty() }
            pull.records().shouldBeEmpty()
        }
    }

    test("only the summary that the review wrote counts") {
        reviewTest {
            val body = summaryOf(HEAD, number = 1, defects = 0)
            gitHub.comment(pull) { comment(body, it) }
            gitHub.comment(pull) { comment(body, it, login = null) }
            gitHub.comment(pull) { review("See $body", it) }
            update().known().reviews.shouldBeEmpty()
        }
    }

    test("a new review of the CI is recorded once") {
        reviewTest {
            val first = updated(summaryOf(HEAD, number = 2, defects = 0))
            first.shouldContainExactly(ciReview(7, 2, HEAD, defects = 0))
            val records = pull.records()
            repeat(2) { update().known().reviews shouldBe first }
            pull.records() shouldBe records
            updated(summaryOf(FIX, number = 3, defects = 1)).map { it.ci?.number }.shouldContainExactly(2L, 3L)
        }
    }

    test("the last finished review counts while the next one runs or after it failed") {
        listOf("**Review running** at `aaaaaaa`", "**Review incomplete** at `aaaaaaa`").forEach { status ->
            reviewTest {
                val records = summaryOf(HEAD, number = 2, defects = 1).lines().take(3)
                updated((records + status).joinToString("\n")).single().run { ci?.number to defects } shouldBe (2L to 1)
            }
        }
    }

    test("a review without a history line counts while the next one runs or after it failed") {
        for (status in listOf("**Review running** at `aaaaaaa`", "**Review incomplete** at `aaaaaaa`\n\nNo login.")) {
            for ((flag, defects) in listOf(" 0" to 0, " 1" to 1, "" to 1)) {
                val records = "<!-- claude-review -->\n<!-- claude-review-head: $HEAD $EARLY W10=$flag -->\n"
                val body = records + status
                withClue(body) {
                    reviewTest { updated(body).shouldContainExactly(ciReview(7, 1, HEAD, defects = defects)) }
                    reviewTest {
                        val recorded = updated("$records**Verdict: BLOCK** at `aaaaaaa`\n\n- DEFECT: 3")
                        recorded.single().defects shouldBe 3
                        updated(body) shouldBe recorded
                    }
                }
            }
        }
    }

    test("the same reviews under another name of the repository are not new") {
        reviewTest {
            pull.threads += thread(review("**DEFECT** Old.", "discussion_r1"))
            val first = updated(summaryOf(HEAD, number = 3, defects = 1))
            renameRepository()
            update().known().reviews shouldBe first
            pull.threads += thread(review("**DEFECT** New.", "discussion_r2"))
            gitHub.summary(pull, summaryOf(FIX, number = 4, defects = 2))
            renameRepository()
            val second = update().known().reviews.last()
            second.ci?.number shouldBe 4
            second.found.single().comment shouldBe CommentAnchor("discussion_r2")
        }
    }

    test("a summary with the line breaks of Windows is read") {
        reviewTest {
            write(localReview(EARLY, defects = 1), ciReview(7, 1, EARLY, defects = 1))
            pull.threads += thread(review("**DEFECT** New.", "discussion_r1"))
            val body = summaryOf(HEAD, number = 2, defects = 1, progress = " repeated-defect").replace("\n", "\r\n")
            updated(body).last().run { Triple(ci?.number, defects, isRepeated) } shouldBe Triple(2L, 1, true)
        }
    }

    test("a summary without a history line is the first review") {
        reviewTest {
            val lines = summaryOf(HEAD, number = 9, defects = 2).lines()
            val body = lines.filterNot { "history" in it }.joinToString("\n")
            updated(body).shouldContainExactly(ciReview(7, 1, HEAD, defects = 2))
        }
    }

    test("a history line without a patch or the progress is read") {
        reviewTest {
            val body = summaryOf(HEAD, number = 4, defects = 1, progress = "").replace(" ab12", " ")
            updated(body).shouldContainExactly(ciReview(7, 4, HEAD, defects = 1))
        }
    }

    test("a summary that cannot be read is no answer about the reviews") {
        val body = summaryOf(HEAD, number = 2, defects = 1)
        val history = "history: 2 1 ab12 progress"
        listOf(
            body.replace("head: $HEAD", "head: 0123456"),
            body.replace(Regex("<!-- claude-review-head.*\n"), ""),
            body.replace(Regex("<!-- claude-review-h.*\n"), ""),
            body.replace(history, "history: x 1 ab12"),
            body.replace(history, "history: 2"),
            body.replace(history, "history: 99999999999 1 ab12"),
            body.replace(Regex("<!-- claude-review-history.*\n"), "").replace("- DEFECT: 1", ""),
        ).forEach {
            withClue(it) {
                reviewTest {
                    gitHub.summary(pull, it)
                    update().missing() shouldStartWith UNREADABLE
                    pull.records().shouldBeEmpty()
                }
            }
        }
    }

    listOf("the same head" to HEAD, "a new head" to FIX).forEach { (name, head) ->
        test("each review counts after the count of the CI started again at $name") {
            reviewTest {
                updated(summaryOf(HEAD, number = 3, defects = 1))
                val first = updated(summaryOf(head, number = 1, defects = 0), startsAgain = true)
                first.map { it.ci?.number to it.ci?.summaryNumber }.shouldContainExactly(3L to 3, 4L to 1)
                updated(summaryOf(head, number = 1, defects = 0)) shouldBe first
                val second = updated(summaryOf(head, number = 2, defects = 1))
                second.last().run { Triple(ci?.number, ci?.summaryNumber, defects) } shouldBe Triple(5L, 2, 1)
                update().known().count shouldBe 5
            }
        }
    }

    test("reviews that nobody saw count after the count of the CI started again") {
        listOf(1 to 3L, 2 to 4L, 3 to 5L, 4 to 6L).forEach { (number, count) ->
            reviewTest {
                updated(summaryOf(HEAD, number = 2, defects = 1))
                updated(summaryOf(HEAD, number = number, defects = 1), startsAgain = true).size shouldBe 2
                update().known().count shouldBe count
                updated(summaryOf(FIX, number = number + 2, defects = 0)).last().ci?.number shouldBe count + 2
            }
        }
    }

    test("the largest number of a review leaves room for a new count") {
        reviewTest {
            updated(summaryOf(HEAD, number = Int.MAX_VALUE, defects = 0))
            val restarted = updated(summaryOf(FIX, number = 1, defects = 0), startsAgain = true).last()
            restarted.ci?.number shouldBe Int.MAX_VALUE + 1L
        }
    }

    test("a summary whose record was broken and that counts again in the same comment is a new review") {
        reviewTest {
            updated(summaryOf(HEAD, number = 1, defects = 0))
            updated(summaryOf(FIX, number = 1, defects = 0)).map { it.ci?.number }.shouldContainExactly(1L, 2L)
        }
    }

    test("defects that are longer than a text together are not new in the next review") {
        reviewTest {
            val ids = List(8) { "discussion_r$it" }
            pull.threads += ids.map { thread(review("**DEFECT** ${"x".repeat(1_000)}", it)) }
            val first = updated(summaryOf(HEAD, number = 1, defects = 8)).single()
            first.found.map { it.comment?.text } shouldBe ids
            update().known().reviews.single().text.length shouldBe 5_000
            pull.threads += thread(review("**DEFECT** New.", "discussion_r9"))
            val second = updated(summaryOf(FIX, number = 2, defects = 9)).last()
            second.found shouldBe listOf(Defect("a.sh:5", CommentAnchor("discussion_r9")))
            second.text shouldBe "- a.sh:5: **DEFECT** New."
            updated(summaryOf(EARLY, number = 3, defects = 0)).last().text shouldBe ""
        }
    }

    test("a repeated defect is recorded only if one is open and a review before it counts") {
        val first = ciReview(7, 1, EARLY, defects = 1)
        listOf(listOf(first) to 1, listOf(first) to 0, emptyList<Review>() to 1, listOf(first, ReviewReset(HEAD)) to 1)
            .forEachIndexed { index, (before, defects) ->
                withClue(index) {
                    reviewTest {
                        write(*before.toTypedArray())
                        pull.threads += thread(review("**DEFECT** New.", "discussion_r1"))
                        val body = summaryOf(HEAD, number = 2, defects = defects, progress = " repeated-defect")
                        updated(body).last().isRepeated shouldBe (index == 0)
                    }
                }
            }
    }

    test("a review records each of its new defects and no other finding") {
        reviewTest {
            pull.threads += thread(review("**DEFECT** One.\nMore.", "discussion_r1"))
            pull.threads += thread(review("**NIT** No.", "discussion_r2"))
            pull.threads += thread(comment("**DEFECT** Of a person.", "discussion_r3"))
            pull.threads += thread(null)
            pull.threads += thread(review("**DEFECT** Old line.", "discussion_r4"), line = null, resolved = true)
            gitHub.comment(pull) { review("`b.sh:3` **DEFECT** Two.", it) }
            updated(summaryOf(HEAD, number = 1, defects = 3)).single().text shouldBe
                "- a.sh:5: **DEFECT** One.\nMore.\n- a.sh:4: **DEFECT** Old line.\n- b.sh:3: `b.sh:3` **DEFECT** Two."
            pull.threads += thread(review("**DEFECT** Three.", "discussion_r5"))
            updated(summaryOf(FIX, number = 2, defects = 4)).last().text shouldBe
                "- a.sh:5: **DEFECT** Three."
        }
    }

    test("a review is not recorded while GitHub does not list all threads") {
        reviewTest {
            pull.threads += thread(review("**DEFECT** One."))
            pull.threadCount = 2
            gitHub.summary(pull, summaryOf(HEAD, number = 1, defects = 2))
            update().missing() shouldBe "GitHub did not list all threads of pull request #7"
            pull.records().shouldBeEmpty()
        }
    }

    test("no answer about one pull request is no answer about the reviews") {
        listOf("view" to "8", "graphql" to "pr=8").forEach { (kind, number) ->
            reviewTest {
                gitHub.summary(pull, summaryOf(HEAD, number = 1, defects = 0))
                gitHub.summary(gitHub.pull(8, state = "CLOSED"), summaryOf(FIX, number = 1, defects = 0))
                gitHub.outcomeOf = { if (kind in it && number in it) Outcome(1, errors = "HTTP 502\n") else null }
                update().missing() shouldBe "HTTP 502"
            }
        }
    }

    test("a reset takes the finished reviews that nobody has recorded") {
        reviewTest {
            write(localReview(HEAD, defects = 1))
            gitHub.summary(pull, summaryOf(HEAD, number = 2, defects = 1))
            write(ReviewReset(HEAD)).run { reviews.size to pastReviews.size } shouldBe (0 to 2)
            update().known().count shouldBe 0
            state().pastReviews.size shouldBe 2
            gitHub.summary(pull, summaryOf(FIX, number = 3, defects = 0))
            update().known().run { count to reviews } shouldBe (1L to listOf(ciReview(7, 3, FIX, defects = 0)))
        }
    }

    test("a review after a reset counts, whichever pull requests the caller names") {
        listOf("other" to "ABC-1: x", TICKET_BRANCH to "x").forEach { (branch, title) ->
            listOf(listOf(7), listOf(9), listOf(5), emptyList()).forEach { pulls ->
                withClue("$branch $pulls") {
                    reviewTest {
                        gitHub.pull(5, state = "MERGED")
                        gitHub.comment(gitHub.pull(9, branch = branch, title = title)) {
                            own(commentOf(listOf(localReview(EARLY, defects = 1), ReviewReset(EARLY))), it)
                        }
                        write(ciReview(7, 3, EARLY, defects = 0), ReviewReset(EARLY))

                        val review = ciReview(7, 4, HEAD, defects = 1)
                        store.write(TICKET, pulls, listOf(review, Resumes(null, 1))).known().resumes?.count shouldBe 1

                        update().known().run { count to reviews } shouldBe (1L to listOf(review))
                    }
                }
            }
        }
    }

    test("a review goes to the Linear issue if every pull request of the ticket is merged") {
        reviewTest {
            pull.state = "MERGED"
            write(localReview(HEAD, defects = 1))
            pull.records().shouldBeEmpty()
            update().known().count shouldBe 1
        }
    }

    test("a review is not written while the pull requests of the ticket cannot be listed") {
        reviewTest {
            gitHub.isLastPageMissing = true
            store.write(TICKET, listOf(7), listOf(localReview(HEAD, defects = 1))).missing() shouldContain
                "a page of the pull requests is missing"
            pull.records().shouldBeEmpty()
        }
    }

    test("a reset is not written while the reviews cannot be read") {
        reviewTest {
            gitHub.summary(pull, "<!-- claude-review -->\n**Verdict: CLEAN** at `0123456`")
            store.write(TICKET, listOf(7), listOf(ReviewReset(HEAD))).missing() shouldStartWith UNREADABLE
            store.write(TICKET, listOf(7), listOf(localReview(HEAD, defects = 0))).known().reviews.size shouldBe 1
        }
    }
})
