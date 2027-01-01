package dev.pmcb.dispatch.observed

import dev.pmcb.dispatch.StateType
import dev.pmcb.dispatch.git.TicketCheckout
import dev.pmcb.dispatch.git.Worktree
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.Answer.Known
import dev.pmcb.dispatch.github.PullRequest
import dev.pmcb.dispatch.github.PullRequestState
import dev.pmcb.dispatch.github.flatMap
import dev.pmcb.dispatch.github.map
import dev.pmcb.dispatch.observed.TicketStatus.Plain
import kotlin.time.Instant

internal data class Observed(
    val at: Instant,
    val tickets: Map<String, ObservedTicket>,
    val sessions: Answer<Sessions>,
)

internal data class LinearIssue(
    val state: StateType,
    val labels: List<String>,
    val owner: String?,
    val blockers: List<String>,
)

internal data class ObservedPullRequest(val number: Int, val content: PullRequest)

internal data class RecordedState(
    val attempts: Int = 0,
    val reportedHead: String? = null,
    val isReportChecked: Boolean = false,
    val confirmedHead: String? = null,
    val parked: String? = null,
    val stuck: String? = null,
    val isHeld: Boolean = false,
    val reviewCount: Long = 0,
    val defects: List<Int> = emptyList(),
    val finishedBlockers: Set<String> = emptySet(),
)

internal data class ObservedTicket(
    val text: Answer<TicketText?>,
    val issue: Answer<LinearIssue>,
    val pull: Answer<ObservedPullRequest?>,
    val checkout: Answer<TicketCheckout>,
    val recorded: Answer<RecordedState>,
    val session: Answer<ObservedSession?>,
) {
    val status: Answer<TicketStatus>
        get() =
            session.flatMap { last ->
                if (last == null || last.isOver) idleStatus(last) else Known(TicketStatus.Running(last.record))
            }

    private fun idleStatus(ended: ObservedSession?): Answer<TicketStatus> =
        pull.flatMap { pull ->
            if (pull?.content?.state == PullRequestState.MERGED) {
                checkout.map(::mergedStatus)
            } else {
                recorded.flatMap { openStatus(it, pull?.content, ended) }
            }
        }

    private fun openStatus(recorded: RecordedState, pull: PullRequest?, ended: ObservedSession?): Answer<TicketStatus> =
        when {
            recorded.parked != null -> Known(TicketStatus.Parked(recorded.parked))
            recorded.stuck != null -> Known(TicketStatus.Stuck(recorded.stuck))
            pull == null || recorded.reportedHead == null ->
                unreportedStatus(wasStarted = recorded.attempts > 0 || ended != null)
            !recorded.isReportChecked -> Known(Plain.DONE)
            pull.isMergeableAt(recorded.confirmedHead) -> Known(Plain.READY_TO_MERGE)
            else -> Known(Plain.IN_REVIEW)
        }

    private fun unreportedStatus(wasStarted: Boolean): Answer<TicketStatus> =
        text.flatMap { text ->
            checkout.map { checkout ->
                when {
                    text == null || text.raw.isEmpty() -> TicketStatus.Stuck("no ticket file")
                    checkout.worktree == Worktree.Foreign ->
                        TicketStatus.Stuck("${checkout.folder} exists but was not created by the dispatcher")
                    wasStarted -> Plain.WAITING
                    else -> Plain.QUEUED
                }
            }
        }
}

private fun mergedStatus(checkout: TicketCheckout): TicketStatus =
    if (checkout.worktree == Worktree.Missing(null)) Plain.REMOVED else Plain.MERGED

private fun PullRequest.isMergeableAt(confirmed: String?): Boolean =
    state == PullRequestState.OPEN && !isDraft && mergeState == "CLEAN" && head == confirmed
