package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.decide.PullRequestStep.MarkReady
import dev.pmcb.dispatch.decide.PullRequestStep.Queue
import dev.pmcb.dispatch.decide.PullRequestStep.ResetPushes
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
import dev.pmcb.dispatch.observed.ObservedPullRequest
import dev.pmcb.dispatch.slotLimit
import dev.pmcb.dispatch.state.EventType
import dev.pmcb.dispatch.state.ReadyMark
import dev.pmcb.dispatch.state.ReportStage
import dev.pmcb.dispatch.state.Reported
import dev.pmcb.dispatch.state.RoundKind
import dev.pmcb.dispatch.state.TicketState
import kotlin.time.Instant
import dev.pmcb.dispatch.decide.PullRequestAction as Action

internal sealed interface PullRequestPlan {
    data class Steps(val steps: List<PullRequestStep>, val reason: String, val log: String? = null) : PullRequestPlan
}

internal fun planPullRequest(
    ticket: String,
    input: PullRequestReading,
    state: TicketState,
    settings: Settings,
): PullRequestPlan {
    val started = state.withoutQueuedRound()
    return when (val decision = decidePullRequest(input, started, settings)) {
        is PullRequestDecision.Read -> decision
        is PullRequestDecision.Act -> {
            val pull = input.pull.orNull()
            if (pull == null || decision.action == Action.LEAVE) {
                PullRequestPlan.Steps(emptyList(), decision.reason, decision.undeclared)
            } else {
                Planner(input, pull, started, decision, settings).plan(ticket)
            }
        }
    }
}

internal fun planReported(input: PullRequestReading, state: TicketState, settings: Settings): PullRequestPlan {
    val pull = input.pull.orNull()
    val started = state.withoutQueuedRound()
    val refusal = pull?.let { decideRefusal(input, it, started, settings) }
    return if (pull == null || refusal == null) {
        PullRequestPlan.Steps(listOf(MarkDone(input.number, input.head)), "")
    } else {
        val refused = input.copy(head = pull.head)
        val planner = Planner(refused, pull, started, refusal, settings)
        planner.draft(listOfNotNull(MarkDone(refused.number, refused.head), planner.save()))
    }
}

internal fun planDraft(
    observed: ObservedPullRequest,
    state: TicketState,
    lastPush: Answer<Instant?>?,
    reason: String,
    next: (List<PullRequestStep>) -> PullRequestPlan,
): PullRequestPlan {
    val (number, pull) = observed
    val isReady = pull.state == PullRequestState.OPEN && !pull.isDraft
    val mark = pull.readyMarks.lastOrNull()?.takeIf { isReady && isByPerson(it, observed, state) }
    val isPushed = mark == null || lastPush?.orNull()?.let { it > mark.at } == true
    val unread = (lastPush as? Answer.Missing)?.takeIf { mark != null }
    return when {
        mark != null && lastPush == null -> PullRequestDecision.Read.LAST_PUSH
        unread != null -> {
            val problem = "could not read when the branch of PR #$number was last pushed: ${unread.reason}"
            PullRequestPlan.Steps(emptyList(), reason, problem)
        }
        else -> next(listOfNotNull(MakeDraft(reason).takeIf { isReady && isPushed }))
    }
}

internal fun planMerged(ticket: String, number: Int, head: String, reason: String): PullRequestPlan.Steps {
    val merged = TicketEvent(EventType.MERGED, ticket, "$number", number, head, reason)
    return PullRequestPlan.Steps(listOf(WithdrawReady, Queue(merged)), reason)
}

private fun isByPerson(mark: Mark, observed: ObservedPullRequest, state: TicketState): Boolean {
    val own = state.readyMark?.takeIf { it.pullRequest == observed.number }
    val isOwn = own != null && observed.content.readyMarks.count { own.previous == null || it.at > own.previous } == 1
    return mark.actor?.isPerson == true && !isOwn
}

private class Planner(
    private val input: PullRequestReading,
    private val pull: PullRequest,
    private val state: TicketState,
    private val act: PullRequestDecision.Act,
    private val settings: Settings,
) {
    private val number = input.number

    fun plan(ticket: String): PullRequestPlan {
        val isConfirmed = act.action == Action.CONFIRM && state.reported == reportOf(ReportStage.READY_TO_MERGE)
        val inReview = save(reportOf(if (isConfirmed) ReportStage.READY_TO_MERGE else ReportStage.IN_REVIEW))
        val first = listOfNotNull(inReview, WithdrawReady)
        return when (act.action) {
            Action.MERGE -> planMerged(ticket, number, pull.head, act.reason)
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
        val plan =
            planDraft(ObservedPullRequest(number, pull), state, input.lastPush, act.reason) { drafted ->
                when {
                    act.action == Action.ROUND -> round(RoundKind.FIX, drafted)
                    act.action == Action.CONFLICT -> round(RoundKind.CONFLICT, drafted)
                    else -> {
                        val park = Park(REVIEW_CAP, act.reason).takeIf { act.action == Action.PARK }
                        PullRequestPlan.Steps(drafted + listOfNotNull(park), act.reason)
                    }
                }
            }
        return if (plan is PullRequestPlan.Steps) plan.copy(steps = first + plan.steps) else plan
    }

    fun save(report: Reported? = null): Save? {
        val isOfTicket = !pull.isFork && pull.branch == input.branch
        val review = if (isOfTicket) newCiReview(ObservedPullRequest(number, pull), state) else null
        val records = listOfNotNull(report.takeIf { it != state.reported }, review.takeIf { act.capReset.isEmpty() })
        return records.ifEmpty { null }?.let(::Save)
    }

    private fun round(kind: RoundKind, first: List<PullRequestStep>): PullRequestPlan {
        val start = input.start ?: return PullRequestDecision.Read.ROUND_START
        val findings = findingsOf(pull, settings)
        val round = nextRound(kind, input.head, findings, state)
        val name = "${kind.text} round ${round.number}: ${act.reason}"
        val sessions = start.sessions.orNull()
        val limit = settings.slotLimit
        return when {
            sessions == null || sessions.ownSlots >= settings[Setting.MAX_JOBS] || state.isHeld ->
                PullRequestPlan.Steps(first, name, (start.sessions as? Answer.Missing)?.reason)
            start.canceledBlocker != null -> {
                val rule = "$BLOCKER_CANCELED${start.canceledBlocker}"
                PullRequestPlan.Steps(first + Park(rule), rule)
            }
            start.openBlocker != null -> PullRequestPlan.Steps(first, "blocked by ${start.openBlocker}")
            limit != null && sessions.machineSlots >= limit ->
                PullRequestPlan.Steps(first, "waits for a free slot in ${settings[Setting.SLOT_DIR]}")
            else -> {
                val save = listOfNotNull(ResetPushes.takeIf { act.capReset.isNotEmpty() }, Save(act.capReset + round))
                val isSaved = round == state.queuedRound
                val begin = StartRound(round, name, roundTasks(kind, findings, settings))
                PullRequestPlan.Steps(first + (if (isSaved) emptyList() else save) + begin, name)
            }
        }
    }

    private fun reportOf(stage: ReportStage) = Reported(input.head, number, stage)

    private fun steps(vararg steps: PullRequestStep?) = PullRequestPlan.Steps(steps.filterNotNull(), act.reason)
}
