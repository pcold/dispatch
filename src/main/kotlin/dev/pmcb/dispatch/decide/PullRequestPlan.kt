package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.decide.PullRequestStep.MarkReady
import dev.pmcb.dispatch.decide.PullRequestStep.Queue
import dev.pmcb.dispatch.decide.PullRequestStep.Save
import dev.pmcb.dispatch.decide.PullRequestStep.StartRound
import dev.pmcb.dispatch.decide.PullRequestStep.WithdrawReady
import dev.pmcb.dispatch.decide.SessionAction.MakeDraft
import dev.pmcb.dispatch.decide.SessionAction.MarkDone
import dev.pmcb.dispatch.decide.SessionAction.Park
import dev.pmcb.dispatch.events.TicketEvent
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.Mark
import dev.pmcb.dispatch.github.PullRequest
import dev.pmcb.dispatch.github.PullRequestState
import dev.pmcb.dispatch.github.orNull
import dev.pmcb.dispatch.state.EventType
import dev.pmcb.dispatch.state.ReadyMark
import dev.pmcb.dispatch.state.ReportStage
import dev.pmcb.dispatch.state.Reported
import dev.pmcb.dispatch.state.RoundKind
import dev.pmcb.dispatch.state.TicketState
import dev.pmcb.dispatch.state.newCiReview
import dev.pmcb.dispatch.decide.PullRequestAction as Action

internal sealed interface PullRequestPlan {
    data class Steps(val steps: List<PullRequestStep>, val reason: String, val log: String? = null) : PullRequestPlan
}

internal fun planPullRequest(
    ticket: String,
    input: PullRequestReading,
    state: TicketState,
    settings: Settings,
): PullRequestPlan =
    when (val decision = decidePullRequest(input, state, settings)) {
        is PullRequestDecision.Read -> decision
        is PullRequestDecision.Act -> {
            val pull = input.pull.orNull()
            if (pull == null || decision.action == Action.LEAVE) {
                PullRequestPlan.Steps(emptyList(), decision.reason, decision.undeclared)
            } else {
                Planner(input, pull, state, decision).plan(ticket)
            }
        }
    }

internal fun planReported(input: PullRequestReading, state: TicketState, settings: Settings): PullRequestPlan {
    val done = MarkDone(input.number, input.head)
    val pull = input.pull.orNull()
    val refusal = pull?.let { decideRefusal(input, it, state, settings) }
    return if (pull == null || refusal == null) {
        PullRequestPlan.Steps(listOf(done), "")
    } else {
        val planner = Planner(input.copy(head = pull.head), pull, state, refusal)
        planner.draft(listOfNotNull(done, planner.save()))
    }
}

private class Planner(
    private val input: PullRequestReading,
    private val pull: PullRequest,
    private val state: TicketState,
    private val act: PullRequestDecision.Act,
) {
    private val number = input.number

    fun plan(ticket: String): PullRequestPlan {
        val isConfirmed = act.action == Action.CONFIRM && state.reported == reportOf(ReportStage.READY_TO_MERGE)
        val inReview = save(reportOf(if (isConfirmed) ReportStage.READY_TO_MERGE else ReportStage.IN_REVIEW))
        val first = listOfNotNull(inReview, WithdrawReady)
        return when (act.action) {
            Action.MERGE -> {
                val merged = TicketEvent(EventType.MERGED, ticket, "$number", number, pull.head, act.reason)
                steps(WithdrawReady, Queue(merged))
            }
            Action.CONFIRM -> {
                val note = "PR #$number is ready to merge"
                val ready = TicketEvent(EventType.READY, ticket, "$number-${input.head}", number, input.head, note)
                val confirmed = Save(listOf(reportOf(ReportStage.READY_TO_MERGE)))
                steps(inReview, Queue(ready), confirmed.takeUnless { isConfirmed })
            }
            Action.READY -> {
                val mark = ReadyMark(input.head, number, pull.readyMarks.lastOrNull()?.at)
                PullRequestPlan.Steps(first + MarkReady(mark), "PR #$number is marked ready, not confirmed yet")
            }
            Action.DRAFT, Action.ROUND, Action.CONFLICT, Action.PARK -> draft(first)
            Action.WAIT, Action.LEAVE -> PullRequestPlan.Steps(first, act.reason)
        }
    }

    fun draft(first: List<PullRequestStep>): PullRequestPlan {
        val push = input.lastPush
        val mark = pull.readyMarks.lastOrNull()?.takeIf { !pull.isDraft && it.isByPerson() }
        val isPushed = mark == null || push?.orNull()?.let { it > mark.at } == true
        val unread = (push as? Answer.Missing)?.takeIf { mark != null }
        val next = listOfNotNull(MakeDraft(act.reason).takeIf { !pull.isDraft && isPushed }, next())
        return when {
            mark != null && push == null -> PullRequestDecision.Read.LAST_PUSH
            unread == null -> PullRequestPlan.Steps(first + next, act.reason)
            else -> {
                val problem = "could not read when the branch of PR #$number was last pushed: ${unread.reason}"
                PullRequestPlan.Steps(first, act.reason, problem)
            }
        }
    }

    fun save(report: Reported? = null): Save? {
        val isOfTicket = pull.state == PullRequestState.OPEN && !pull.isFork && pull.branch == input.branch
        val review = if (isOfTicket) newCiReview(number, pull, state).orNull() else null
        val records = act.capReset.ifEmpty { listOfNotNull(review) }
        return (listOfNotNull(report.takeIf { it != state.reported }) + records).ifEmpty { null }?.let(::Save)
    }

    private fun next(): PullRequestStep? =
        when (act.action) {
            Action.ROUND -> StartRound(RoundKind.FIX, input.head, act.reason)
            Action.CONFLICT -> StartRound(RoundKind.CONFLICT, input.head, act.reason)
            Action.PARK -> Park(REVIEW_CAP, act.reason)
            Action.LEAVE, Action.MERGE, Action.CONFIRM, Action.READY, Action.DRAFT, Action.WAIT -> null
        }

    private fun Mark.isByPerson(): Boolean {
        val own = state.readyMark?.takeIf { it.pullRequest == number }
        val isOwn = own != null && pull.readyMarks.count { own.previous == null || it.at > own.previous } == 1
        return actor?.isPerson == true && !isOwn
    }

    private fun reportOf(stage: ReportStage) = Reported(input.head, number, stage)

    private fun steps(vararg steps: PullRequestStep?) = PullRequestPlan.Steps(steps.filterNotNull(), act.reason)
}
