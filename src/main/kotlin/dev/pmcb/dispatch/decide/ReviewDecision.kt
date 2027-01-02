package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.github.Findings
import dev.pmcb.dispatch.github.PullRequestState
import dev.pmcb.dispatch.observed.ObservedPullRequest
import dev.pmcb.dispatch.state.ReviewHistory
import dev.pmcb.dispatch.state.ReviewReset
import dev.pmcb.dispatch.state.StateRecord
import dev.pmcb.dispatch.state.TicketState

internal val controlCharacter = Regex("\\p{Cntrl}")

internal sealed interface ReviewDecision {
    data class Allow(val isExtraRound: Boolean) : ReviewDecision

    data class Park(val detail: String) : ReviewDecision
}

internal fun decideReviews(history: ReviewHistory, pull: ObservedPullRequest?, cap: Long): ReviewDecision {
    val lackOfProgress = history.damage ?: history.lackOfProgress
    return when {
        lackOfProgress != null -> ReviewDecision.Park(lackOfProgress.replace(controlCharacter, " "))
        history.count < cap -> ReviewDecision.Allow(isExtraRound = false)
        pull?.isBlocked == true && history.hasExtraRoundAt(cap) -> ReviewDecision.Allow(isExtraRound = true)
        else -> ReviewDecision.Park("all $cap reviews are used (REVIEW_CAP)${history.lastDefect}")
    }
}

internal fun reviewsAfterInput(pull: ObservedPullRequest?, state: TicketState): List<StateRecord> =
    if (state.parked?.rule == REVIEW_CAP) listOf(ReviewReset(pull?.content?.head)) else emptyList()

private val ObservedPullRequest.isBlocked: Boolean
    get() =
        content.state == PullRequestState.OPEN &&
            Findings(content, labels = emptyList(), defersNits = false).blockingVerdict != null
