package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.decide.PullRequestAction.CONFIRM
import dev.pmcb.dispatch.decide.PullRequestAction.CONFLICT
import dev.pmcb.dispatch.decide.PullRequestAction.DRAFT
import dev.pmcb.dispatch.decide.PullRequestAction.LEAVE
import dev.pmcb.dispatch.decide.PullRequestAction.MERGE
import dev.pmcb.dispatch.decide.PullRequestAction.PARK
import dev.pmcb.dispatch.decide.PullRequestAction.READY
import dev.pmcb.dispatch.decide.PullRequestAction.ROUND
import dev.pmcb.dispatch.decide.PullRequestAction.WAIT
import dev.pmcb.dispatch.decide.PullRequestDecision.Act
import dev.pmcb.dispatch.decide.PullRequestDecision.Read
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.Answer.Known
import dev.pmcb.dispatch.github.FIX
import dev.pmcb.dispatch.github.Findings
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.checkRun
import dev.pmcb.dispatch.github.checks
import dev.pmcb.dispatch.github.comment
import dev.pmcb.dispatch.github.json
import dev.pmcb.dispatch.github.nodes
import dev.pmcb.dispatch.github.pullRequest
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.state.Attempt
import dev.pmcb.dispatch.state.ReviewHistory
import dev.pmcb.dispatch.state.ReviewReset
import dev.pmcb.dispatch.state.Round
import dev.pmcb.dispatch.state.RoundKind
import dev.pmcb.dispatch.state.StateRecord
import dev.pmcb.dispatch.state.TicketState
import dev.pmcb.dispatch.state.ciReview
import dev.pmcb.dispatch.state.localReview
import dev.pmcb.dispatch.state.recordOf
import dev.pmcb.dispatch.state.toLine
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

private const val CAP = "of CI_CAP=2"
private const val NO_PROGRESS = "the DEFECT count did not drop, from 1 to 1"
private const val COMMENTS = "unanswered comments of a person: pull request"
private val green = "commits" to checks(checkRun("SUCCESS"))
private val open = "isDraft" to "false"
private val conflict = "mergeable" to json("CONFLICTING")
private val defect = "reviewThreads" to nodes(defectThread)
private val blocked = "comments" to nodes(blockVerdict)
private val commented = "comments" to nodes(comment("Rename it."))
private val noProgress = arrayOf<StateRecord>(localReview(FIX, defects = 1), localReview(HEAD, defects = 1))
private val asked = Attempt(HEAD, 1, isAskedForEdgeCases = true)
private val gate = Setting.FINDINGS_GATE to "/gate"
private val localReviews = Setting.LOCAL_REVIEW to "review.yml"

private fun round(kind: RoundKind, head: String = HEAD, commentsOnly: Boolean = false) =
    Round(head, kind, 1, isForCommentsOnly = commentsOnly)

private fun stateOf(records: List<StateRecord>) = records.fold(TicketState(), TicketState::plus)

private fun decide(
    vararg fields: Pair<String, String>,
    records: List<StateRecord> = emptyList(),
    settings: List<Pair<Setting<*>, String>> = emptyList(),
    head: String = HEAD,
    pushes: Int = 0,
    hasReviewStarted: Boolean = false,
    added: Answer<String>? = null,
    gate: Outcome? = null,
    history: List<StateRecord> = records,
): PullRequestDecision {
    val state = stateOf(records)
    val reading =
        PullRequestReading(
            TicketColumn.IN_REVIEW,
            number = 7,
            head,
            branch = "dispatch/abc-1-x",
            Known(pullRequest(green, *fields)),
            ReviewHistory(stateOf(history)),
            pushes,
            hasReviewStarted = hasReviewStarted,
            added = added,
            gate = gate,
        )
    val texts = mapOf<Setting<*>, String>(Setting.LOCAL_REVIEW to "", Setting.CI_CAP to "2") + settings
    return decidePullRequest(reading, state, Settings(texts))
}

class PullRequestDecisionSpec : FunSpec({
    val ready = Act(READY, "the ready check passed")

    test("a draft that passes is marked ready and then confirmed") {
        decide() shouldBe ready
        decide("mergeStateStatus" to json("BLOCKED")) shouldBe ready
        decide(open) shouldBe Act(CONFIRM, "PR #7 is ready to merge at $HEAD")
    }

    test("a pull request that passes waits for the answer of GitHub about merging") {
        decide("mergeable" to json("UNKNOWN")) shouldBe
            Act(WAIT, "GitHub has not checked PR #7 for merge conflicts yet")
        decide(open, "mergeStateStatus" to json("BLOCKED")) shouldBe Act(WAIT, "the merge state of PR #7 is BLOCKED")
    }

    test("a pull request without an answer stays as it is") {
        val reading =
            PullRequestReading(
                TicketColumn.DONE,
                7,
                HEAD,
                "b",
                Answer.Missing("x"),
                ReviewHistory(TicketState()),
                pushes = 0,
                hasReviewStarted = false,
            )
        decidePullRequest(reading, TicketState(), Settings(emptyMap())) shouldBe
            Act(LEAVE, "could not read PR #7; see dispatch.log")
    }

    test("a pull request that is merged or closed or of another branch is not checked") {
        val merged = "state" to json("MERGED")
        val other = Act(WAIT, "PR #7 is not from the branch of the ticket")
        decide(merged, defect) shouldBe Act(MERGE, "PR #7 is merged")
        decide("state" to json("CLOSED"), defect) shouldBe Act(WAIT, "PR #7 is CLOSED")
        decide("headRefName" to json("other"), merged) shouldBe other
        decide("headRefName" to json("DISPATCH/abc-1-x")) shouldBe other
        decide("isCrossRepository" to "true", merged) shouldBe other
    }

    test("a failed check makes it a draft") {
        decide("commits" to checks(checkRun("FAILURE"))) shouldBe Act(DRAFT, "failed checks: test")
    }

    test("the settings name the review checks and the labels of findings") {
        decide(settings = listOf(Setting.REVIEW_CHECKS to "a\nb")) shouldBe
            Act(DRAFT, "review checks without a success at the head: a, b")
        decide(defect, settings = listOf(Setting.FINDING_LABELS to "Bug")) shouldBe
            Act(DRAFT, "unresolved review threads: 1")
    }

    test("a head without a passed local review is a draft") {
        val unreviewed = Act(DRAFT, "the local review has not passed at $HEAD")
        val on = listOf(localReviews)
        decide(settings = on) shouldBe ready
        decide(settings = on, hasReviewStarted = true) shouldBe unreviewed
        decide(settings = on, records = listOf(localReview(FIX, 0))) shouldBe unreviewed
        decide(settings = on, records = listOf(localReview(HEAD, 1))) shouldBe unreviewed
        decide(settings = on, records = listOf(localReview(FIX, 1), ciReview(7, 1, HEAD, 0))) shouldBe unreviewed
        decide(settings = on, records = listOf(localReview(HEAD, 0)), hasReviewStarted = true) shouldBe ready
        decide(settings = on, records = listOf(localReview(HEAD, 0), ReviewReset(HEAD))) shouldBe ready
        decide(settings = on, records = listOf(ciReview(7, 1, FIX, 0))) shouldBe ready
        decide(records = listOf(localReview(FIX, 0)), hasReviewStarted = true) shouldBe ready
    }

    test("another head and a verdict and a comment come before a missing local review") {
        fun action(vararg fields: Pair<String, String>, head: String = HEAD) =
            (decide(*fields, settings = listOf(localReviews), head = head, hasReviewStarted = true) as Act).reason
        action(head = FIX) shouldBe "the head is $HEAD, not the reported $FIX"
        action(blocked) shouldBe "unaddressed review findings: verdict BLOCK at 0123456"
        action(commented) shouldBe COMMENTS
        action(defect) shouldBe "the local review has not passed at $HEAD"
    }

    test("findings get one fix round at a head") {
        val found = "DEFECT at a.sh:5"
        val fix = Act(ROUND, "unaddressed review findings: $found")
        decide(defect) shouldBe fix
        decide(defect, records = listOf(round(RoundKind.FIX, FIX))) shouldBe fix
        decide(defect, records = listOf(round(RoundKind.FIX, commentsOnly = true))) shouldBe fix
        decide(defect, records = listOf(round(RoundKind.CONFLICT))) shouldBe fix
        decide(defect, records = listOf(round(RoundKind.FIX))) shouldBe
            Act(DRAFT, "review findings are still open after a fix round at this head: $found")
        decide(blocked, records = listOf(round(RoundKind.FIX))) shouldBe
            Act(PARK, "the review verdict is BLOCK after a fix round at this head: verdict BLOCK at 0123456")
    }

    test("a used cap parks instead of a fix round") {
        val reason = "no fix round is left because"
        decide(defect, pushes = 1) shouldBe Act(ROUND, "unaddressed review findings: DEFECT at a.sh:5")
        decide(defect, pushes = 2) shouldBe Act(PARK, "$reason $CAP: DEFECT at a.sh:5")
        decide(defect, records = noProgress.toList()) shouldBe Act(PARK, "$reason $NO_PROGRESS: DEFECT at a.sh:5")
        decide(defect, records = noProgress.toList(), pushes = 3) shouldBe Act(PARK, "$reason $CAP: DEFECT at a.sh:5")
        decide(defect, records = listOf(round(RoundKind.FIX)), pushes = 2) shouldBe
            Act(DRAFT, "review findings are still open after a fix round at this head: DEFECT at a.sh:5")
    }

    test("a review that only the history of the ticket has uses the cap") {
        val elsewhere = List(5) { ciReview(6, it + 1, FIX, defects = 5 - it) }
        decide(defect, history = elsewhere) shouldBe
            Act(
                PARK,
                "no fix round is left because all 5 reviews are used (REVIEW_CAP), and the last one found a DEFECT: " +
                    "DEFECT at a.sh:5",
            )
        decide(commented, history = elsewhere) shouldBe Act(ROUND, COMMENTS, capReset = listOf(ReviewReset(HEAD)))
    }

    test("a used cap does not stop a pull request that passes") {
        decide(pushes = 2, records = noProgress.toList()) shouldBe ready
        decide("commits" to checks(checkRun(null, status = "QUEUED")), defect, pushes = 2) shouldBe
            Act(WAIT, "checks are still running")
    }

    test("a comment that no round had starts the caps again") {
        val used = noProgress.toList()
        val reset = Act(ROUND, COMMENTS, capReset = listOf(ReviewReset(HEAD)))
        decide(commented, records = used, pushes = 2) shouldBe reset
        decide(commented, records = used + roundFor(FIX, "issuecomment-1"), pushes = 2) shouldBe reset
    }

    test("a comment that had a round at an older head keeps the used caps") {
        val heard = listOf(roundFor(FIX, "issuecomment-8"))
        decide(commented, records = heard) shouldBe Act(ROUND, COMMENTS)
        decide(commented, records = heard, pushes = 2) shouldBe
            Act(PARK, "no fix round is left because $CAP: pull request")
    }

    test("a comment that had its round at this head makes it a draft") {
        decide(commented, records = listOf(roundFor(HEAD, "issuecomment-8"))) shouldBe
            Act(DRAFT, "comments of a person are unanswered after a fix round at this head: pull request")
    }

    test("a recorded comment gets no second round in a repository whose name looks like a token") {
        val comment = "comments" to nodes(comment("Rename it.").replace("/o/r/", "/o/flight_tracker/"))
        decide(comment) shouldBe Act(ROUND, COMMENTS, capReset = listOf(ReviewReset(HEAD)))
        val asked = Findings(pullRequest(comment), labels = emptyList(), defersNits = false).unanswered
        val written = roundFor(HEAD).copy(comments = asked.map { it.anchor }).toLine()
        decide(comment, records = listOfNotNull(recordOf(written)), pushes = 1) shouldBe
            Act(DRAFT, "comments of a person are unanswered after a fix round at this head: pull request")
    }

    test("a merge conflict gets one round at a head") {
        val start = Act(CONFLICT, "PR #7 has merge conflicts")
        decide(conflict) shouldBe start
        decide(conflict, defect) shouldBe start
        decide(conflict, "commits" to checks()) shouldBe start
        decide(conflict, records = listOf(round(RoundKind.FIX), round(RoundKind.CONFLICT, FIX))) shouldBe start
        decide(conflict, records = listOf(round(RoundKind.CONFLICT))) shouldBe
            Act(DRAFT, "PR #7 still has merge conflicts after a conflict round at this head")
        decide(conflict, "commits" to checks(checkRun(null, status = "QUEUED"))) shouldBe
            Act(WAIT, "checks are still running")
    }

    test("a used cap parks instead of a conflict round") {
        val parked = Act(PARK, "PR #7 has merge conflicts, and no round is left because $CAP")
        decide(conflict, pushes = 2) shouldBe parked
        decide(conflict, defect, pushes = 2) shouldBe parked
        decide(conflict, defect, "commits" to checks(), records = noProgress.toList()) shouldBe
            Act(PARK, "PR #7 has merge conflicts, and no round is left because $NO_PROGRESS")
        decide(conflict, pushes = 2, head = FIX) shouldBe Act(DRAFT, "the head is $HEAD, not the reported $FIX")
    }

    test("the edge cases are checked only if the last prompt asked for them") {
        decide(added = Known("")) shouldBe ready
        decide(records = listOf(asked.copy(isAskedForEdgeCases = false)), added = Known("")) shouldBe ready
        decide(records = listOf(asked), added = Known("")) shouldBe
            Act(DRAFT, "the edge-case table is not complete: the description has no heading \"## Edge cases\"")
    }

    test("the diff is read only for a complete table of a pull request that passes") {
        val table = "bodyHTML" to json(edgeCaseTable("`test_empty`"))
        val records = listOf(asked)
        decide(table, records = records) shouldBe Read.DIFF
        decide(table, records = records, added = Known("test_empty")) shouldBe ready
        decide(table, records = records, added = Known("")) shouldBe
            Act(DRAFT, "the edge-case table is not complete: the pull request adds no line with test_empty")
        decide(table, records = records, added = Answer.Missing("x")) shouldBe
            Act(WAIT, "could not read the diff of PR #7; see dispatch.log")
        decide(table, defect, records = records) shouldBe Act(ROUND, "unaddressed review findings: DEFECT at a.sh:5")
    }

    test("a conflict comes before the edge cases") {
        decide(conflict, records = listOf(asked)) shouldBe Act(CONFLICT, "PR #7 has merge conflicts")
        decide(conflict, records = listOf(asked), pushes = 2) shouldBe
            Act(PARK, "PR #7 has merge conflicts, and no round is left because $CAP")
    }

    test("the findings gate decides by its exit code") {
        fun gated(exitCode: Int?) = decide(settings = listOf(gate), gate = Outcome(exitCode, "finding"))
        gated(0) shouldBe ready
        gated(1) shouldBe Act(DRAFT, "the findings gate reports open findings")
        listOf(2, 126, 127, 137, -1, null).forEach {
            withClue(it) { gated(it) shouldBe Act(WAIT, "the findings gate gave no answer") }
        }
    }

    test("the findings gate runs only if it is set and everything else passes") {
        val on = listOf(gate)
        decide(settings = on) shouldBe Read.FINDINGS_GATE
        decide(conflict, settings = on) shouldBe Read.FINDINGS_GATE
        decide(defect, settings = on) shouldBe Act(ROUND, "unaddressed review findings: DEFECT at a.sh:5")
        decide(settings = on, records = listOf(asked)) shouldBe
            Act(DRAFT, "the edge-case table is not complete: the description has no heading \"## Edge cases\"")
        decide(gate = Outcome(1)) shouldBe ready
    }
})
