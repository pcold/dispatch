package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.github.Findings
import dev.pmcb.dispatch.github.PullRequestState
import dev.pmcb.dispatch.github.ciSummary
import dev.pmcb.dispatch.github.defectComments
import dev.pmcb.dispatch.observed.ObservedPullRequest
import dev.pmcb.dispatch.state.CiNumber
import dev.pmcb.dispatch.state.Defect
import dev.pmcb.dispatch.state.Review
import dev.pmcb.dispatch.state.ReviewReset
import dev.pmcb.dispatch.state.StateRecord
import dev.pmcb.dispatch.state.TicketState

private const val PARK_RULE = "review-cap"
private val controlCharacter = Regex("\\p{Cntrl}")

internal sealed interface ReviewDecision {
    data class Allow(val isExtraRound: Boolean) : ReviewDecision

    data class Park(val detail: String) : ReviewDecision
}

internal fun decideReviews(state: TicketState, pull: ObservedPullRequest?, cap: Long): ReviewDecision {
    val history = ReviewHistory(listOfNotNull(pull?.let { newCiReview(it, state) }).fold(state, TicketState::plus))
    val lackOfProgress = damageIn(state) ?: history.lackOfProgress
    return when {
        lackOfProgress != null -> ReviewDecision.Park(lackOfProgress.replace(controlCharacter, " "))
        history.count < cap -> ReviewDecision.Allow(isExtraRound = false)
        pull?.isBlocked == true && history.hasExtraRoundAt(cap) -> ReviewDecision.Allow(isExtraRound = true)
        else -> ReviewDecision.Park("all $cap reviews are used (REVIEW_CAP)${history.lastDefect}")
    }
}

internal fun newCiReview(pull: ObservedPullRequest, state: TicketState): Review? =
    ciReview(pull, state).takeIf { pull.content.ciSummary?.isFinished == true }

internal fun reviewsAfterInput(pull: ObservedPullRequest?, state: TicketState): List<StateRecord> =
    if (state.parked?.rule == PARK_RULE) restartReviews(pull, state) else emptyList()

internal fun restartReviews(pull: ObservedPullRequest?, state: TicketState): List<StateRecord> =
    listOfNotNull(pull?.let { ciReview(it, state) }, ReviewReset(pull?.content?.head))

private fun ciReview(pull: ObservedPullRequest, state: TicketState): Review? {
    val summary = pull.content.takeIf { it.state == PullRequestState.OPEN }?.ciSummary ?: return null
    val known = state.pastReviews + state.reviews
    val last = known.filter { it.ci?.pullRequest == pull.number }.maxByOrNull { it.ci?.number ?: 0 }
    if (summary.number <= (last?.ci?.number ?: 0)) return null
    val reported = known.flatMap { it.found }.map { it.comment }
    val new = pull.content.defectComments.filterNot { it.anchor in reported }
    val isBack =
        summary.isMarkedRepeated || summary.defects > new.size ||
            (last != null && last.defects > 0 && last.head == summary.head)
    return Review(
        summary.head,
        CiNumber(pull.number, summary.number),
        summary.defects,
        isRepeated = summary.defects > 0 && last in state.reviews && isBack,
        text = new.joinToString("\n") { "- ${listOfNotNull(it.place, it.body).joinToString(": ")}" },
        found = new.map { Defect(it.place, it.anchor) },
    )
}

private val ObservedPullRequest.isBlocked: Boolean
    get() =
        content.state == PullRequestState.OPEN &&
            Findings(content, labels = emptyList(), defersNits = false).blockingVerdict != null

private fun damageIn(state: TicketState): String? =
    "the record of its reviews is damaged: ${state.damaged.joinToString()}"
        .takeIf { state.damaged.isNotEmpty() && state.sinceDamage.filterIsInstance<ReviewReset>().isEmpty() }
