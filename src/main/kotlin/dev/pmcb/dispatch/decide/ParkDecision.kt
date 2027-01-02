package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.StateType
import dev.pmcb.dispatch.decide.PullRequestStep.OpenDraft
import dev.pmcb.dispatch.decide.PullRequestStep.Queue
import dev.pmcb.dispatch.decide.PullRequestStep.ResetPushes
import dev.pmcb.dispatch.decide.PullRequestStep.Save
import dev.pmcb.dispatch.decide.SessionAction.Park
import dev.pmcb.dispatch.decide.SessionAction.Resume
import dev.pmcb.dispatch.events.TicketEvent
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.OWN_STATUS
import dev.pmcb.dispatch.github.PullRequestState
import dev.pmcb.dispatch.github.WORKER_MARK
import dev.pmcb.dispatch.github.map
import dev.pmcb.dispatch.github.orNull
import dev.pmcb.dispatch.observed.Blocker
import dev.pmcb.dispatch.observed.ObservedPullRequest
import dev.pmcb.dispatch.observed.TicketText
import dev.pmcb.dispatch.state.EventType
import dev.pmcb.dispatch.state.ParkInput
import dev.pmcb.dispatch.state.ParkInputs
import dev.pmcb.dispatch.state.Parked
import dev.pmcb.dispatch.state.TicketState
import dev.pmcb.dispatch.state.Unparked
import dev.pmcb.dispatch.state.publicText
import kotlin.time.Instant

private const val OWN_DRAFT = "$WORKER_MARK The engine opened this draft"
private const val TITLE_LIMIT = 200
private val nothing = PullRequestPlan.Steps(emptyList(), "")

internal data class BlockerAnswer(val isMerged: Answer<Boolean>, val linear: StateType?)

internal data class ParkReading(
    val ticket: String,
    val pull: Answer<ObservedPullRequest?>,
    val base: Answer<String>,
    val at: Instant,
    val text: TicketText = TicketText("", emptyList()),
    val blockers: Map<String, BlockerAnswer> = emptyMap(),
    val hasCommits: Boolean = false,
    val lastPush: Answer<Instant?>? = null,
)

internal fun planPark(park: Park, reading: ParkReading, state: TicketState): PullRequestPlan =
    withPull(reading, park.rule) { pull ->
        val before = state.parked
        val isCanceled = park.rule.startsWith(BLOCKER_CANCELED)
        val named = if (park.rule.startsWith(BLOCKED_BY)) park.rule.removePrefix(BLOCKED_BY) else before?.blocker
        val inputs = before?.inputs ?: inputsOf(pull, reading.base).orNull()
        val parked = Parked(pull?.content?.head, park.rule, park.detail, inputs, named)
        val key = "${state.attempt?.number ?: 0}" + if (isCanceled) "-${reading.at.epochSeconds}" else ""
        val event = Queue(TicketEvent(EventType.PARKED, reading.ticket, key, note = parked.why))
        val draft = PullRequestKey(TicketColumn.PARKING, PullRequestColumn.BRANCH_OPEN)
        planDraft(pull, state, reading, actFor(draft, pull?.number ?: 0, "", park.rule).reason) { drafted ->
            val steps = drafted + listOfNotNull(event, openDraft(reading, pull), Save(listOf(parked)))
            PullRequestPlan.Steps(steps, parked.why)
        }
    }

internal fun decideParked(reading: ParkReading, state: TicketState): PullRequestPlan {
    val parked = state.parked
    val queued = state.queuedUnpark
    if (parked == null && queued == null) return nothing
    return withPull(reading, reason = "") { pull ->
        when {
            pull?.content?.isFork == true -> nothing
            pull?.content?.state == PullRequestState.MERGED -> {
                val key = PullRequestKey(TicketColumn.PARKED, PullRequestColumn.BRANCH_MERGED)
                val reason = actFor(key, pull.number, pull.content.head).reason
                planMerged(reading.ticket, pull.number, pull.content.head, reason)
            }
            parked == null -> queued?.let { planUnpark(reading, pull, state, it) } ?: nothing
            else -> planBlockers(reading, pull, state, parked) ?: planInputs(reading, pull, state, parked)
        }
    }
}

private fun planBlockers(
    reading: ParkReading,
    pull: ObservedPullRequest?,
    state: TicketState,
    parked: Parked,
): PullRequestPlan? {
    if (!parked.rule.startsWith(BLOCKED_BY) && !parked.rule.startsWith(BLOCKER_CANCELED)) return null
    val blockers = listOfNotNull(parked.blocker?.let { Blocker(it, it) }) + reading.text.blockers
    val rule = unfinishedBlocker(blockers, reading, parked.rule)
    return when {
        rule == parked.rule -> null
        rule == null -> {
            val finished = blockers.mapNotNull { it.ticket }.distinct()
            planUnpark(reading, pull, state, Unparked(pull?.content?.head, ParkInput.BLOCKER, finished))
        }
        rule.startsWith(BLOCKER_CANCELED) -> planPark(Park(rule), reading, state)
        else -> PullRequestPlan.Steps(listOf(Save(listOf(parked.copy(rule = rule)))), rule)
    }
}

private fun unfinishedBlocker(blockers: List<Blocker>, reading: ParkReading, current: String): String? {
    val rules =
        blockers.mapNotNull { (text, ticket) ->
            val answer = reading.blockers[ticket]
            val isMerged = answer?.isMerged?.orNull()
            val isUnknown = answer?.linear == null || (answer.linear == StateType.CANCELED && isMerged == null)
            when {
                ticket == null ->
                    "$BLOCKED_BY'$text', which is not a ${reading.ticket.substringBeforeLast('-')} ticket"
                isMerged == true || answer?.linear == StateType.COMPLETED -> null
                answer?.linear == StateType.CANCELED && isMerged == false -> "$BLOCKER_CANCELED$ticket"
                isUnknown && current == "$BLOCKER_CANCELED$ticket" -> current
                else -> "$BLOCKED_BY$ticket"
            }
        }
    return rules.find { it.startsWith(BLOCKER_CANCELED) } ?: rules.firstOrNull()
}

private fun planInputs(
    reading: ParkReading,
    pull: ObservedPullRequest?,
    state: TicketState,
    parked: Parked,
): PullRequestPlan {
    val now =
        when (val answer = inputsOf(pull, reading.base)) {
            is Answer.Known -> answer.value
            is Answer.Missing -> return PullRequestPlan.Steps(emptyList(), "", answer.reason)
        }
    val old = parked.inputs
    val isOpen = pull?.content?.state == PullRequestState.OPEN
    val isOwnDraft = old?.base == null && pull?.content?.description?.startsWith(OWN_DRAFT) == true
    val known = if (isOwnDraft) old?.copy(base = now.base) else old
    val input = known?.newestIn(now)?.takeIf { isOpen }
    if (input != null) return planUnpark(reading, pull, state, Unparked(pull?.content?.head, input))
    val next =
        when {
            known == null -> now
            isOpen -> now.copy(base = known.base, label = known.label, comment = known.comment)
            else -> known
        }
    val save = Save(listOf(parked.copy(inputs = next))).takeIf { next != old }
    return PullRequestPlan.Steps(listOfNotNull(openDraft(reading, pull), save), "")
}

private fun inputsOf(pull: ObservedPullRequest?, base: Answer<String>): Answer<ParkInputs> {
    val content = pull?.content ?: return Answer.Known(ParkInputs(null, null, null, null, null, resolvedThreads = 0))
    return base.map { mergeBase ->
        ParkInputs(
            mergeBase,
            content.lastLabelChange,
            content.lastPersonComment,
            content.lastPersonReady,
            content.lastApproval,
            content.threadsResolvedByPerson,
        )
    }
}

private fun ParkInputs.newestIn(now: ParkInputs): ParkInput? =
    listOf(
        ParkInput.BASE to (now.base != base),
        ParkInput.LABELS to now.label.isAfter(label),
        ParkInput.COMMENTS to now.comment.isAfter(comment),
        ParkInput.READY to now.ready.isAfter(ready),
        ParkInput.APPROVAL to now.approval.isAfter(approval),
        ParkInput.THREADS to (now.resolvedThreads > resolvedThreads),
    ).lastOrNull { (_, isNew) -> isNew }?.first

private fun Instant?.isAfter(old: Instant?): Boolean = this != null && (old == null || this > old)

private fun planUnpark(
    reading: ParkReading,
    pull: ObservedPullRequest?,
    state: TicketState,
    unparked: Unparked,
): PullRequestPlan {
    val change = "a change: ${unparked.input.text}"
    val reason = "no longer parked, because of $change"
    val reset = reviewsAfterInput(pull, state)
    return planDraft(pull, state, reading, "a resume is queued: $change") { drafted ->
        val save = Save(reset + unparked).takeIf { state.queuedUnpark == null }
        val resume = Resume(0, reason).takeIf { !state.isHeld }
        val resetPushes = ResetPushes.takeIf { reset.isNotEmpty() }
        PullRequestPlan.Steps(listOfNotNull(resetPushes) + drafted + listOfNotNull(save, resume), reason)
    }
}

private fun planDraft(
    pull: ObservedPullRequest?,
    state: TicketState,
    reading: ParkReading,
    reason: String,
    next: (List<PullRequestStep>) -> PullRequestPlan,
): PullRequestPlan = if (pull == null) next(emptyList()) else planDraft(pull, state, reading.lastPush, reason, next)

private fun openDraft(reading: ParkReading, pull: ObservedPullRequest?): OpenDraft? {
    if (pull != null || !reading.hasCommits) return null
    val ticket = reading.ticket
    val line = reading.text.raw.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim().trimStart('#').trim()
    val isNamed = line == ticket || line.startsWith("$ticket:") || line.startsWith("$ticket ")
    val title = if (isNamed) line else listOf(ticket, line).filter { it.isNotEmpty() }.joinToString(": ")
    val body =
        "$OWN_DRAFT because $ticket is parked and its branch had no pull request. " +
            "The commit status `$OWN_STATUS` says why it is parked."
    return OpenDraft(publicText(title, TITLE_LIMIT), body)
}

private fun withPull(
    reading: ParkReading,
    reason: String,
    plan: (ObservedPullRequest?) -> PullRequestPlan,
): PullRequestPlan =
    when (val answer = reading.pull) {
        is Answer.Known -> plan(answer.value)
        is Answer.Missing -> PullRequestPlan.Steps(emptyList(), reason, answer.reason)
    }
