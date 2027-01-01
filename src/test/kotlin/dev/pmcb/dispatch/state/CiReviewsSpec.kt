package dev.pmcb.dispatch.state

import dev.pmcb.dispatch.FakeLinear
import dev.pmcb.dispatch.Linear
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.FIX
import dev.pmcb.dispatch.github.FakeGitHub
import dev.pmcb.dispatch.github.FakePull
import dev.pmcb.dispatch.github.FakePulls
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.comment
import dev.pmcb.dispatch.github.known
import dev.pmcb.dispatch.github.link
import dev.pmcb.dispatch.github.missing
import dev.pmcb.dispatch.github.review
import dev.pmcb.dispatch.github.summaryOf
import dev.pmcb.dispatch.github.thread
import dev.pmcb.dispatch.process.Outcome
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import java.nio.file.Path
import kotlin.io.path.createTempDirectory

private const val TICKET = "ABC-1"
private const val UNREADABLE = "the summary of the review on pull request #7 cannot be read"

private class ReviewTest {
    val gitHub = FakePulls()
    val pull: FakePull = gitHub.pull(7)
    val fake: FakeGitHub = FakeGitHub { gitHub.answer(it, bodyOfLast()) }
    private val lock: Path = createTempDirectory("dispatch-test").resolve("records.lock")
    val store = StateStore(fake.reader(), fake.writer(), Linear(FakeLinear(), key = null) {}, lock)

    init {
        listOf(lock.parent, lock).forEach { it.toFile().deleteOnExit() }
    }

    private fun bodyOfLast() = fake.runner.commands.last().input

    fun update(): Answer<TicketState> = store.recordReviews(TICKET, gitHub.pulls.map { it.number })

    fun updated(summary: String): List<Review> {
        gitHub.summary(pull, summary)
        return update().known().reviews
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
            updated(summaryOf(FIX, number = 3, defects = 1)).map { it.ci?.number }.shouldContainExactly(2, 3)
        }
    }

    test("the last finished review counts while the next one runs or after it failed") {
        listOf("**Review running** at `aaaaaaa`", "**Review incomplete** at `aaaaaaa`").forEach { status ->
            reviewTest {
                val records = summaryOf(HEAD, number = 2, defects = 1).lines().take(3)
                updated((records + status).joinToString("\n")).single().run { ci?.number to defects } shouldBe (2 to 1)
            }
        }
    }

    test("a summary with the line breaks of Windows is read") {
        reviewTest {
            val body = summaryOf(HEAD, number = 2, defects = 1, progress = " repeated-defect").replace("\n", "\r\n")
            updated(body).single().run { Triple(ci?.number, defects, isRepeated) } shouldBe Triple(2, 1, true)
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
                    update().missing() shouldBe UNREADABLE
                    pull.records().shouldBeEmpty()
                }
            }
        }
    }

    test("a review whose count started again is a new one") {
        reviewTest {
            updated(summaryOf(HEAD, number = 3, defects = 1))
            updated(summaryOf(FIX, number = 1, defects = 0)).last() shouldBe ciReview(7, 4, FIX, defects = 0)
            updated(summaryOf(FIX, number = 1, defects = 0)).size shouldBe 2
        }
    }

    test("a repeated defect is recorded only if one is open") {
        listOf(1 to true, 0 to false).forEach { (defects, isRepeated) ->
            reviewTest {
                val body = summaryOf(HEAD, number = 2, defects = defects, progress = " repeated-defect")
                updated(body).single().isRepeated shouldBe isRepeated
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
            val url = gitHub.comment(pull) { review("`b.sh:3` **DEFECT** Two.", it) }
            updated(summaryOf(HEAD, number = 1, defects = 3)).single().text shouldBe
                "- ${link("discussion_r1")}: a.sh:5: **DEFECT** One.\nMore.\n" +
                "- ${link("discussion_r4")}: a.sh:4: **DEFECT** Old line.\n- $url: `b.sh:3` **DEFECT** Two."
            pull.threads += thread(review("**DEFECT** Three.", "discussion_r5"))
            updated(summaryOf(FIX, number = 2, defects = 4)).last().text shouldBe
                "- ${link("discussion_r5")}: a.sh:5: **DEFECT** Three."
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
            update().known().run { reviewCount to pastReviews.size } shouldBe (0L to 2)
            gitHub.summary(pull, summaryOf(FIX, number = 3, defects = 0))
            update().known().run { reviewCount to history } shouldBe (1L to listOf(ciReview(7, 3, FIX, defects = 0)))
        }
    }

    test("a reset is not written while the reviews cannot be read") {
        reviewTest {
            gitHub.summary(pull, "<!-- claude-review -->\n**Verdict: CLEAN** at `0123456`")
            store.write(TICKET, listOf(7), listOf(ReviewReset(HEAD))).missing() shouldBe UNREADABLE
            store.write(TICKET, listOf(7), listOf(localReview(HEAD, defects = 0))).known().reviews.size shouldBe 1
        }
    }
})
