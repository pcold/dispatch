package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.decide.PullRequestDecision.Read
import dev.pmcb.dispatch.decide.PullRequestPlan.Steps
import dev.pmcb.dispatch.decide.PullRequestStep.MarkReady
import dev.pmcb.dispatch.decide.PullRequestStep.Queue
import dev.pmcb.dispatch.decide.PullRequestStep.ResetPushes
import dev.pmcb.dispatch.decide.PullRequestStep.Save
import dev.pmcb.dispatch.decide.PullRequestStep.StartRound
import dev.pmcb.dispatch.decide.PullRequestStep.WithdrawReady
import dev.pmcb.dispatch.decide.SessionAction.MakeDraft
import dev.pmcb.dispatch.decide.SessionAction.Park
import dev.pmcb.dispatch.events.TicketEvent
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.Answer.Known
import dev.pmcb.dispatch.github.FIX
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.checkRun
import dev.pmcb.dispatch.github.checks
import dev.pmcb.dispatch.github.comment
import dev.pmcb.dispatch.github.json
import dev.pmcb.dispatch.github.nodes
import dev.pmcb.dispatch.github.pullRequest
import dev.pmcb.dispatch.github.thread
import dev.pmcb.dispatch.observed.ObservedPullRequest
import dev.pmcb.dispatch.observed.Sessions
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.state.Attempt
import dev.pmcb.dispatch.state.EventType
import dev.pmcb.dispatch.state.ReadyMark
import dev.pmcb.dispatch.state.ReportStage
import dev.pmcb.dispatch.state.Reported
import dev.pmcb.dispatch.state.ReviewReset
import dev.pmcb.dispatch.state.Round
import dev.pmcb.dispatch.state.RoundKind
import dev.pmcb.dispatch.state.StateRecord
import dev.pmcb.dispatch.state.TicketState
import dev.pmcb.dispatch.state.ciReview
import dev.pmcb.dispatch.state.recordOf
import dev.pmcb.dispatch.state.toLine
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

private const val UNREAD = "could not read when the branch of PR #7 was last pushed"
private val passing = "commits" to checks(checkRun("SUCCESS"))
internal val open = "isDraft" to "false"
internal val blocked = "comments" to nodes(blockVerdict)
internal val reviewedByCi =
    "comments" to
        nodes(
            summary(
                "<!-- claude-review-head: $HEAD x -->",
                "<!-- claude-review-history: 1 1 x -->",
                "**Verdict: BLOCK** at `0123456`",
                "- DEFECT: 1",
            ),
        )
internal val commented = "comments" to nodes(comment("Rename it."))
internal val conflict = "mergeable" to json("CONFLICTING")
internal val running = "commits" to checks(checkRun(null, status = "QUEUED"))
private val failed = "commits" to checks(checkRun("FAILURE"))
private val defect = "reviewThreads" to nodes(defectThread)
private val fixed = Round(HEAD, RoundKind.FIX, 1, isForCommentsOnly = false)
internal val conflictRound = Round(HEAD, RoundKind.CONFLICT, 1, isForCommentsOnly = false)
internal val MERGE_TASK =
    """
    - The pull request has merge conflicts with main. If GitHub reports none any more, skip this item. Otherwise:
      - Do not wait for checks first. None is running, and CI may not start while there is a conflict.
      - Run "git fetch origin" and "git merge origin/main". Never rebase, and never force-push.
      - Resolve each conflict only with what main and the branch already have, if that is enough. Commit the merge
        without any other change. Fixes for findings and failed checks go into commits of their own after it.
      - Then run this, and push once when it passes: make test
      - Wait for the checks at the new head. Ask for a new review only if the last verdict was not carried to that head.
    """.trimIndent()
internal val inReview = reported(ReportStage.IN_REVIEW)
internal val toInReview = Save(listOf(inReview))

internal fun reported(stage: ReportStage, head: String = HEAD) = Reported(head, 7, stage)

internal fun at(hour: Int) = Instant.parse("2026-01-02T00:00:00Z") + hour.hours

private fun event(type: String, hour: Int, actor: String?) =
    """{"__typename":"$type","createdAt":"${at(hour)}","actor":${actor?.let {
        """{"login":"x","__typename":"$it"}"""
    }}}"""

internal fun ready(hour: Int, actor: String? = "User") = event("ReadyForReviewEvent", hour, actor)

private fun draft(hour: Int) = event("ConvertToDraftEvent", hour, "User")

internal fun marks(vararg events: String) = "timelineItems" to nodes(*events)

internal val markedByPerson = marks(ready(2))

internal fun reading(
    vararg fields: Pair<String, String>,
    head: String = HEAD,
    pushes: Int = 0,
    lastPush: Answer<Instant?>? = null,
    start: RoundStart? = RoundStart(Known(Sessions(emptyMap(), emptyList()))),
) = PullRequestReading(
    TicketColumn.IN_REVIEW,
    number = 7,
    head,
    branch = "dispatch/abc-1-x",
    Known(pullRequest(passing, *fields)),
    pushes,
    hasReviewStarted = false,
    lastPush = lastPush,
    start = start,
)

internal fun settings(vararg texts: Pair<Setting<*>, String>) =
    Settings(
        mapOf<Setting<*>, String>(Setting.LOCAL_REVIEW to "", Setting.CI_CAP to "2", Setting.GATES to "make test") +
            texts,
    )

internal fun stateOf(vararg records: StateRecord) = records.fold(TicketState(), TicketState::plus)

private fun plan(
    vararg fields: Pair<String, String>,
    records: List<StateRecord> = listOf(inReview),
    lastPush: Answer<Instant?>? = null,
    pushes: Int = 0,
) = planPullRequest(
    "ABC-1",
    reading(*fields, pushes = pushes, lastPush = lastPush),
    stateOf(*records.toTypedArray()),
    settings(),
)

private fun PullRequestPlan.steps() = shouldBeInstanceOf<Steps>().steps

internal const val VERDICT_TASK =
    "- verdict BLOCK at 0123456, which only a new commit or a new review can change: " +
        "https://github.com/o/r/pull/7#issuecomment-1"

internal fun begin(round: Round, reason: String, vararg tasks: String): Array<PullRequestStep> =
    arrayOf(Save(listOf(round)), StartRound(round, "${round.of.text} round ${round.number}: $reason", tasks.toList()))

private fun draftSteps(reason: String) = Steps(listOf(WithdrawReady, MakeDraft(reason)), reason)

private class Case(
    val check: PullRequestCheck,
    vararg val fields: Pair<String, String>,
    val head: String = HEAD,
    val records: List<StateRecord> = emptyList(),
    val settings: Map<Setting<*>, String> = emptyMap(),
    val pushes: Int = 0,
    val added: Answer<String>? = null,
    val gate: Int? = null,
    val isStarted: Boolean = false,
)

private val asked = Attempt(HEAD, 1, isAskedForEdgeCases = true)
private val table = "bodyHTML" to json(edgeCaseTable("`test_empty`"))
private val gated = mapOf<Setting<*>, String>(Setting.FINDINGS_GATE to "/gate")

private val cases =
    listOf(
        Case(PullRequestCheck.OTHER_HEAD, head = FIX),
        Case(PullRequestCheck.UNREVIEWED, settings = mapOf(Setting.LOCAL_REVIEW to "review.yml"), isStarted = true),
        Case(PullRequestCheck.UNLISTED, "commits" to checks(oid = FIX)),
        Case(PullRequestCheck.TOO_MANY, "commits" to checks(checkRun("SUCCESS"), total = 101)),
        Case(PullRequestCheck.RUNNING, running),
        Case(PullRequestCheck.COMMENTED, commented),
        Case(PullRequestCheck.BLOCKED, blocked),
        Case(PullRequestCheck.STILL_BLOCKED, blocked, records = listOf(fixed)),
        Case(PullRequestCheck.CAPPED, defect, pushes = 2),
        Case(PullRequestCheck.NO_CHECKS, "commits" to checks()),
        Case(PullRequestCheck.UNADDRESSED, defect),
        Case(PullRequestCheck.STILL_UNADDRESSED, defect, records = listOf(fixed)),
        Case(PullRequestCheck.FAILED, failed),
        Case(PullRequestCheck.REVIEW_MISSING, settings = mapOf(Setting.REVIEW_CHECKS to "review")),
        Case(PullRequestCheck.THREADS, "reviewThreads" to nodes(thread(null))),
        Case(PullRequestCheck.STILL_COMMENTED, commented, records = listOf(roundFor(HEAD, "issuecomment-8"))),
        Case(PullRequestCheck.UNREAD_COMMENTS, "comments" to nodes(total = 101)),
        Case(PullRequestCheck.LOST_FINDINGS, "comments" to nodes(summary("- DEFECT: 1"))),
        Case(PullRequestCheck.EDGE_CASES, records = listOf(asked)),
        Case(PullRequestCheck.EDGE_CASES_UNKNOWN, table, records = listOf(asked), added = Answer.Missing("x")),
        Case(PullRequestCheck.FINDINGS, settings = gated, gate = 1),
        Case(PullRequestCheck.FINDINGS_UNKNOWN, settings = gated, gate = 2),
        Case(PullRequestCheck.PASS),
    )

private fun Case.decide(isDraft: Boolean): Pair<PullRequestDecision.Act, List<PullRequestStep>> {
    val reading =
        reading(*fields, "isDraft" to "$isDraft", head = head, pushes = pushes)
            .copy(added = added, gate = gate?.let { Outcome(it) }, hasReviewStarted = isStarted)
    val state = stateOf(reported(ReportStage.IN_REVIEW, head), *records.toTypedArray())
    val settings = settings(*settings.toList().toTypedArray())
    return decidePullRequest(reading, state, settings).shouldBeInstanceOf<PullRequestDecision.Act>() to
        planPullRequest("ABC-1", reading, state, settings).steps().filterNot { it is Save || it is ResetPushes }
}

class PullRequestPlanSpec : FunSpec({
    test("each result of the ready check has its steps") {
        cases.map { it.check } shouldContainExactlyInAnyOrder
            PullRequestCheck.entries - PullRequestCheck.UNKNOWN
        cases.forEach { case ->
            listOf(true, false).forEach { isDraft ->
                withClue("${case.check} draft=$isDraft") {
                    val (act, steps) = case.decide(isDraft = isDraft)
                    act.action shouldBe (
                        case.check.action
                            ?: if (isDraft) PullRequestAction.READY else PullRequestAction.CONFIRM
                    )
                    val last =
                        when (act.action) {
                            PullRequestAction.ROUND -> steps.last().shouldBeInstanceOf<StartRound>()
                            PullRequestAction.PARK -> Park("review-cap", act.reason)
                            PullRequestAction.READY -> MarkReady(ReadyMark(HEAD, 7, previous = null))
                            PullRequestAction.CONFLICT,
                            PullRequestAction.CONFIRM,
                            PullRequestAction.DRAFT,
                            PullRequestAction.WAIT,
                            PullRequestAction.MERGE,
                            PullRequestAction.LEAVE,
                            -> null
                        }
                    val keeps = setOf(PullRequestAction.WAIT, PullRequestAction.READY)
                    val makesDraft = !isDraft && act.action !in keeps
                    steps shouldBe
                        if (act.action == PullRequestAction.CONFIRM) {
                            listOf(Queue(readyEvent))
                        } else {
                            listOfNotNull(WithdrawReady, MakeDraft(act.reason).takeIf { makesDraft }, last)
                        }
                }
            }
        }
    }

    test("a merge conflict starts its round or parks after the pull request is a draft") {
        val reason = "PR #7 has merge conflicts"
        plan(open, conflict) shouldBe
            Steps(
                listOf(WithdrawReady, MakeDraft(reason), *begin(conflictRound, reason, MERGE_TASK)),
                "conflict round 1: $reason",
            )
        val capped = "$reason, and no round is left because of CI_CAP=2"
        plan(open, conflict, pushes = 2) shouldBe
            Steps(listOf(WithdrawReady, MakeDraft(capped), Park("review-cap", capped)), capped)
    }

    test("a done ticket is in review as soon as the pull request can be read") {
        val done = listOf(reported(ReportStage.DONE))
        listOf(arrayOf(running), arrayOf("state" to json("CLOSED")), arrayOf("headRefName" to json("other"))).forEach {
            plan(*it, records = done).steps() shouldBe listOf(toInReview, WithdrawReady)
        }
        plan(records = done).steps().first() shouldBe toInReview
        plan(records = emptyList()).steps().first() shouldBe toInReview
        plan(running, records = listOf(reported(ReportStage.IN_REVIEW, FIX))).steps().first() shouldBe toInReview
    }

    test("an unreadable pull request changes nothing") {
        val reading = reading().copy(pull = Answer.Missing("x"))
        planPullRequest("ABC-1", reading, stateOf(reported(ReportStage.DONE)), settings()) shouldBe
            Steps(emptyList(), "could not read PR #7; see dispatch.log")
    }

    test("an undeclared combination changes nothing and is logged") {
        val reading = reading(running).copy(ticket = TicketColumn.STUCK)
        planPullRequest("ABC-1", reading, stateOf(), settings()) shouldBe
            Steps(emptyList(), "", "undeclared pull request action: stuck draft running CLEAN/MERGEABLE")
    }

    test("a pull request that passes is marked ready and confirmed only in the next pass") {
        plan() shouldBe
            Steps(
                listOf(WithdrawReady, MarkReady(ReadyMark(HEAD, 7, previous = null))),
                "PR #7 is marked ready, not confirmed yet",
            )
        plan(open) shouldBe
            Steps(
                listOf(Queue(readyEvent), Save(listOf(reported(ReportStage.READY_TO_MERGE)))),
                "PR #7 is ready to merge at $HEAD",
            )
    }

    test("the ready event is saved before the ticket is ready to merge") {
        val confirmed = Save(listOf(reported(ReportStage.READY_TO_MERGE)))
        plan(open, records = listOf(reported(ReportStage.DONE))).steps() shouldBe
            listOf(toInReview, Queue(readyEvent), confirmed)
        plan(open, records = listOf(reported(ReportStage.READY_TO_MERGE))).steps() shouldBe listOf(Queue(readyEvent))
        plan(open, records = listOf(reported(ReportStage.READY_TO_MERGE, FIX))).steps() shouldBe
            listOf(toInReview, Queue(readyEvent), confirmed)
        readyEvent.id shouldBe "ABC-1-ready-7-$HEAD"
    }

    test("a ticket that was ready to merge goes back and its event is withdrawn") {
        val confirmed = listOf(reported(ReportStage.READY_TO_MERGE))
        plan(open, "mergeStateStatus" to json("UNKNOWN"), records = confirmed) shouldBe
            Steps(listOf(toInReview, WithdrawReady), "the merge state of PR #7 is UNKNOWN")
        plan(open, failed, records = confirmed).steps() shouldBe
            listOf(toInReview, WithdrawReady, MakeDraft("failed checks: test"))
    }

    test("a merged pull request queues its event at its own head") {
        val merged = TicketEvent(EventType.MERGED, "ABC-1", "7", 7, FIX, "PR #7 is merged")
        plan("state" to json("MERGED"), "headRefOid" to json(FIX)) shouldBe
            Steps(listOf(WithdrawReady, Queue(merged)), "PR #7 is merged")
        merged.id shouldBe "ABC-1-merged-7"
    }

    test("only the withdrawal of an event can fail without an end of the plan") {
        WithdrawReady.mustSucceed shouldBe false
        listOf(toInReview, Queue(readyEvent), MakeDraft("x"), Park("review-cap"), plan().steps().last())
            .forEach { withClue(it) { it.mustSucceed shouldBe true } }
    }

    test("a new review of the CI is saved before a round or a park") {
        plan(reviewedByCi).steps().first() shouldBe
            Save(listOf(requireNotNull(newCiReview(observed(reviewedByCi), stateOf()))))
        plan(reviewedByCi, records = listOf(inReview, ciReview(7, 1, HEAD, 1))).steps().first() shouldBe WithdrawReady
    }

    test("a review of a pull request that is not an open one of the ticket is not saved") {
        listOf("headRefName" to json("other"), "isCrossRepository" to "true", "state" to json("CLOSED")).forEach {
            withClue(it) { plan(reviewedByCi, it).steps().filterIsInstance<Save>() shouldBe emptyList() }
        }
    }

    test("a new comment of a person starts the caps again with the same save") {
        val steps = plan(commented, records = listOf(reported(ReportStage.DONE)), pushes = 2).steps()
        steps.dropLast(1) shouldBe
            listOf(
                toInReview,
                WithdrawReady,
                ResetPushes,
                Save(listOf(ReviewReset(HEAD), roundFor(HEAD, "issuecomment-8"))),
            )
    }

    test("the mark of a person stays until a later push") {
        val kept = Steps(listOf(WithdrawReady), "failed checks: test")
        plan(open, failed, markedByPerson) shouldBe Read.LAST_PUSH
        plan(open, failed, markedByPerson, lastPush = Known(at(1))) shouldBe kept
        plan(open, failed, markedByPerson, lastPush = Known(at(2))) shouldBe kept
        plan(open, failed, markedByPerson, lastPush = Known(null)) shouldBe kept
        plan(open, failed, markedByPerson, lastPush = Known(at(3))) shouldBe draftSteps("failed checks: test")
    }

    test("the last push is read only if it can decide") {
        plan(failed, markedByPerson).steps() shouldBe listOf(WithdrawReady)
        plan(open, running, markedByPerson).steps() shouldBe listOf(WithdrawReady)
        plan(open, failed, marks(ready(2, "Bot"))) shouldBe draftSteps("failed checks: test")
        plan(open, markedByPerson).steps().first() shouldBe Queue(readyEvent)
    }

    test("an unknown last push leaves the pull request as it is and starts nothing") {
        val unknown = Answer.Missing("HTTP 502")
        listOf(emptyList(), listOf(fixed)).forEach { rounds ->
            val plan = plan(open, blocked, markedByPerson, records = listOf(inReview) + rounds, lastPush = unknown)
            plan.steps().filterNot { it is Save } shouldBe listOf(WithdrawReady)
            plan.shouldBeInstanceOf<Steps>().log shouldBe "$UNREAD: HTTP 502"
        }
    }

    test("a round and a park go on while the mark of a person stays") {
        val pushed = Known(at(1))
        val reviewed = listOf(inReview, ciReview(7, 1, HEAD, 1))
        plan(open, blocked, markedByPerson, records = reviewed, lastPush = pushed).steps() shouldBe
            listOf(
                WithdrawReady,
                *begin(fixed, "unaddressed review findings: verdict BLOCK at 0123456", VERDICT_TASK),
            )
        plan(open, blocked, markedByPerson, records = reviewed + fixed, lastPush = pushed).steps().last() shouldBe
            Park(
                "review-cap",
                "the review verdict is BLOCK after a fix round at this head: verdict BLOCK at 0123456",
            )
    }

    test("a mark without a person does not count") {
        val made = draftSteps("failed checks: test")
        plan(open, failed) shouldBe made
        plan(open, failed, marks(ready(2, null))) shouldBe made
        plan(open, failed, marks(ready(1), ready(2, "Bot"))) shouldBe made
        plan(open, failed, marks(ready(1, "Bot"), ready(2))) shouldBe Read.LAST_PUSH
        plan(open, failed, marks(draft(1))) shouldBe made
    }

    test("the recorded mark tells that of the engine from that of a person") {
        fun planOf(mark: ReadyMark, vararg events: String) =
            plan(open, failed, marks(*events), records = listOf(inReview, mark))
        val made = draftSteps("failed checks: test")
        val first = ReadyMark(HEAD, 7, previous = null)
        val second = ReadyMark(HEAD, 7, previous = at(1))
        planOf(first, ready(2)) shouldBe made
        planOf(second, ready(1), ready(2)) shouldBe made
        planOf(second, ready(1), draft(2), ready(3)) shouldBe made
        planOf(second, ready(1), ready(2), draft(3), ready(4)) shouldBe Read.LAST_PUSH
        planOf(second, ready(1)) shouldBe Read.LAST_PUSH
        planOf(first.copy(pullRequest = 6), ready(2)) shouldBe Read.LAST_PUSH
    }

    test("the mark of the engine is recorded with the last one before it") {
        plan(marks(ready(1), draft(2), ready(3), draft(4))).steps().last() shouldBe
            MarkReady(ReadyMark(HEAD, 7, previous = at(3)))
        plan(marks(draft(4))).steps().last() shouldBe MarkReady(ReadyMark(HEAD, 7, previous = null))
    }

    test("a recorded mark and a report are the same after they are written and read") {
        val records = ReportStage.entries.map(::reported) + ReadyMark(HEAD, 7, null) + ReadyMark(HEAD, 7, at(1))
        records.map { recordOf(it.toLine()) } shouldBe records
    }
})

internal val readyEvent = TicketEvent(EventType.READY, "ABC-1", "7-$HEAD", 7, HEAD, "PR #7 is ready to merge")

internal fun observed(vararg fields: Pair<String, String>) =
    ObservedPullRequest(7, pullRequest(passing, *fields))
