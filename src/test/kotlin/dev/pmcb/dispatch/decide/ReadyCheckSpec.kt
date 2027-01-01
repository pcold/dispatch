package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.decide.PullRequestCheck.BLOCKED
import dev.pmcb.dispatch.decide.PullRequestCheck.COMMENTED
import dev.pmcb.dispatch.decide.PullRequestCheck.FAILED
import dev.pmcb.dispatch.decide.PullRequestCheck.LOST_FINDINGS
import dev.pmcb.dispatch.decide.PullRequestCheck.NO_CHECKS
import dev.pmcb.dispatch.decide.PullRequestCheck.OTHER_HEAD
import dev.pmcb.dispatch.decide.PullRequestCheck.PASS
import dev.pmcb.dispatch.decide.PullRequestCheck.REVIEW_MISSING
import dev.pmcb.dispatch.decide.PullRequestCheck.RUNNING
import dev.pmcb.dispatch.decide.PullRequestCheck.STILL_COMMENTED
import dev.pmcb.dispatch.decide.PullRequestCheck.THREADS
import dev.pmcb.dispatch.decide.PullRequestCheck.TOO_MANY
import dev.pmcb.dispatch.decide.PullRequestCheck.UNADDRESSED
import dev.pmcb.dispatch.decide.PullRequestCheck.UNLISTED
import dev.pmcb.dispatch.decide.PullRequestCheck.UNREAD_COMMENTS
import dev.pmcb.dispatch.github.CommentAnchor
import dev.pmcb.dispatch.github.FIX
import dev.pmcb.dispatch.github.Findings
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.checkRun
import dev.pmcb.dispatch.github.checks
import dev.pmcb.dispatch.github.comment
import dev.pmcb.dispatch.github.json
import dev.pmcb.dispatch.github.nodes
import dev.pmcb.dispatch.github.pullRequest
import dev.pmcb.dispatch.github.review
import dev.pmcb.dispatch.github.status
import dev.pmcb.dispatch.github.thread
import dev.pmcb.dispatch.state.Round
import dev.pmcb.dispatch.state.RoundKind
import dev.pmcb.dispatch.state.recordOf
import dev.pmcb.dispatch.state.toLine
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe

private const val NEWER = "2027-01-01T00:00:00Z"
private const val OLDER = "2025-01-01T00:00:00Z"
private const val AI_REVIEW = "review / AI review"
private val labels = listOf("DEFECT", "NEEDS JUSTIFICATION")
private val green = checkRun("SUCCESS")

private fun check(
    vararg fields: Pair<String, String>,
    head: String = HEAD,
    reviews: List<String> = emptyList(),
    last: Round? = null,
): Readiness {
    val pull = pullRequest("commits" to checks(green), *fields)
    return readyCheck(pull, Findings(pull, labels, defersNits = false), head, reviews, last)
}

private fun checkOf(vararg contexts: String, reviews: List<String> = emptyList()) =
    check("commits" to checks(*contexts), reviews = reviews)

internal fun roundFor(head: String, vararg comments: String) =
    Round(head, RoundKind.FIX, 1, isForCommentsOnly = true, comments.map(::CommentAnchor))

internal fun summary(vararg lines: String) =
    review(listOf("<!-- claude-review -->", *lines).joinToString("\r\n"), "issuecomment-1")

internal val blockVerdict = summary("**Verdict: BLOCK** at `0123456`")
internal val defectThread = thread(review("**DEFECT** No."), review("**DEFECT** No."))

class ReadyCheckSpec : FunSpec({
    val queued = checkRun(null, status = "QUEUED")
    val failure = checkRun("FAILURE", name = "b")
    val verdictAndCount = summary("**Verdict: BLOCK** at `0123456`", "- DEFECT: 1")
    val inOrder =
        listOf(
            OTHER_HEAD to ("headRefOid" to json(FIX)),
            UNLISTED to ("commits" to checks(queued, failure, total = 101, oid = FIX)),
            TOO_MANY to ("commits" to checks(queued, failure, total = 101)),
            RUNNING to ("commits" to checks(queued, failure)),
            COMMENTED to ("reviews" to nodes(comment("Split it.", "pullrequestreview-5"), total = 101)),
            BLOCKED to ("comments" to nodes(verdictAndCount)),
            NO_CHECKS to ("commits" to checks()),
            UNADDRESSED to ("reviewThreads" to nodes(defectThread, thread(null))),
            FAILED to ("commits" to checks(green, failure)),
            REVIEW_MISSING to ("commits" to checks(green)),
            THREADS to ("reviewThreads" to nodes(thread(null))),
            UNREAD_COMMENTS to ("reviews" to nodes(total = 101)),
            LOST_FINDINGS to ("comments" to nodes(summary("- DEFECT: 1"))),
        )

    test("the first problem counts") {
        inOrder.forEachIndexed { index, (expected, field) ->
            val reviews =
                listOf("review").filter {
                    index <=
                        inOrder.indexOfFirst { (check) ->
                            check == REVIEW_MISSING
                        }
                }
            val later = inOrder.drop(index + 1).reversed().map { it.second }
            withClue(expected) { check(*later.toTypedArray(), field, reviews = reviews).check shouldBe expected }
        }
    }

    test("a pull request without a problem passes") {
        check() shouldBe Readiness(PASS)
    }

    test("another head is named") {
        check(head = FIX) shouldBe Readiness(OTHER_HEAD, HEAD)
    }

    test("a head without a listed commit is unlisted") {
        check("commits" to nodes()) shouldBe Readiness(UNLISTED)
    }

    test("a head without a run has no checks") {
        val none = Readiness(NO_CHECKS)
        check("commits" to nodes("""{"commit":{"oid":"$HEAD","statusCheckRollup":null}}""")) shouldBe none
        checkOf() shouldBe none
        checkOf(checkRun("SKIPPED")) shouldBe none
    }

    test("the status of the engine is not a check") {
        checkOf(status("dispatch/state", "FAILURE")) shouldBe Readiness(NO_CHECKS)
        checkOf(green, status("dispatch/state", "PENDING")) shouldBe Readiness(PASS)
    }

    test("any result other than success and neutral fails") {
        listOf("FAILURE", "CANCELLED", "TIMED_OUT", "STALE", "NEW_RESULT").forEach {
            withClue(it) { checkOf(checkRun(it)) shouldBe Readiness(FAILED, "test") }
        }
        checkOf(checkRun("NEUTRAL")) shouldBe Readiness(PASS)
        checkOf(green, status("deploy", "ERROR")) shouldBe Readiness(FAILED, "deploy")
    }

    test("failed checks are named once in order and on one line") {
        val runs =
            listOf("b", "a\nc", "a\nc").mapIndexed {
                index,
                name,
                ->
                checkRun("FAILURE", name, event = "e$index")
            }
        checkOf(*runs.map { it.replace("\n", "\\n") }.toTypedArray()) shouldBe Readiness(FAILED, "a c, b")
    }

    test("the newest run of a check counts unless it is skipped") {
        checkOf(checkRun("FAILURE"), checkRun("SUCCESS", at = NEWER)) shouldBe Readiness(PASS)
        checkOf(checkRun("SUCCESS", at = NEWER), checkRun("FAILURE")) shouldBe Readiness(PASS)
        checkOf(green, checkRun("FAILURE", at = NEWER)) shouldBe Readiness(FAILED, "test")
        checkOf(checkRun("FAILURE"), checkRun("SKIPPED", at = NEWER)) shouldBe Readiness(FAILED, "test")
        checkOf(green, checkRun("FAILURE", at = OLDER, event = "push")) shouldBe Readiness(FAILED, "test")
    }

    test("an old run that has not ended counts as running") {
        checkOf(green, checkRun(null, status = "IN_PROGRESS", at = OLDER)) shouldBe Readiness(RUNNING)
        checkOf(green, status("deploy", "PENDING")) shouldBe Readiness(RUNNING)
        checkOf(green, status("deploy", "EXPECTED")) shouldBe Readiness(RUNNING)
    }

    test("each review check needs a success") {
        val reviews = listOf(AI_REVIEW, "a second")
        val first = checkRun("SUCCESS", AI_REVIEW)
        checkOf(green, reviews = reviews) shouldBe Readiness(REVIEW_MISSING, "$AI_REVIEW, a second")
        listOf("SKIPPED", "NEUTRAL").forEach {
            withClue(it) {
                checkOf(first, checkRun(it, "a second"), reviews = reviews) shouldBe
                    Readiness(REVIEW_MISSING, "a second")
            }
        }
        checkOf(first, status("a second", "SUCCESS"), reviews = reviews) shouldBe Readiness(PASS)
        checkOf(first, checkRun("SUCCESS", "A Second"), reviews = reviews).check shouldBe REVIEW_MISSING
    }

    test("open findings are named with their places") {
        check("reviewThreads" to nodes(defectThread)) shouldBe Readiness(UNADDRESSED, "DEFECT at a.sh:5")
        check("reviewThreads" to nodes(defectThread), "comments" to nodes(blockVerdict)) shouldBe
            Readiness(BLOCKED, "DEFECT at a.sh:5, verdict BLOCK at 0123456")
        check("comments" to nodes(review("**NIT** No."))) shouldBe Readiness(PASS)
    }

    test("only open threads that are no finding count") {
        check("reviewThreads" to nodes(thread(null), thread(null), thread(null, resolved = true))) shouldBe
            Readiness(THREADS, "2")
    }

    test("a comment of a person gets one round at a head") {
        val comments = "comments" to nodes(comment("Rename it."), comment("Why?", "issuecomment-10"))
        val asked = Readiness(COMMENTED, "pull request")
        check(comments) shouldBe asked
        check(comments, last = roundFor(HEAD)) shouldBe asked
        check(comments, last = roundFor(HEAD, "issuecomment-8")) shouldBe asked
        val heard = arrayOf("issuecomment-8", "issuecomment-10")
        check(comments, last = roundFor(FIX, *heard)) shouldBe asked
        check(comments, last = roundFor(HEAD, *heard)) shouldBe Readiness(STILL_COMMENTED, "pull request")
    }

    test("a round still knows its comments after it is written and read") {
        val comment = comment("Rename it.").replace("/o/r/", "/o/flight_tracker/")
        val comments = "comments" to nodes(comment)
        val asked = Findings(pullRequest(comments), labels, defersNits = false).unanswered
        asked.map { it.url } shouldBe listOf("https://github.com/o/flight_tracker/pull/7#issuecomment-8")
        val last = recordOf(roundFor(HEAD).copy(comments = asked.map { it.anchor }).toLine()) as Round
        last.comments.shouldContainExactly(CommentAnchor("issuecomment-8"))
        check(comments, last = last) shouldBe Readiness(STILL_COMMENTED, "pull request")
    }

    test("another problem comes before a comment that had its round") {
        val comments = "comments" to nodes(comment("Rename it."))
        val last = roundFor(HEAD, "issuecomment-8")
        check(comments, "reviewThreads" to nodes(thread(null)), last = last) shouldBe Readiness(THREADS, "1")
        check(comments, "reviews" to nodes(total = 101), last = last).check shouldBe STILL_COMMENTED
    }

    test("comments without an answer are named by their places") {
        val ask = comment("Why?", "discussion_r7")
        check("reviewThreads" to nodes(thread(ask, ask)), "comments" to nodes(comment("Rename it."))) shouldBe
            Readiness(COMMENTED, "a.sh:5, pull request")
    }
})
