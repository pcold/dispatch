package dev.pmcb.dispatch.state

import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.CiSummary
import dev.pmcb.dispatch.github.Connection
import dev.pmcb.dispatch.github.GitHubReader
import dev.pmcb.dispatch.github.PullRequest
import dev.pmcb.dispatch.github.ciSummary
import dev.pmcb.dispatch.github.defectComments
import dev.pmcb.dispatch.github.flatMap
import dev.pmcb.dispatch.github.ifPresent
import dev.pmcb.dispatch.github.map

internal fun GitHubReader.newReviews(pulls: List<Int>, state: TicketState): Answer<List<Review>> =
    pulls.sorted().fold<Int, Answer<List<Review>>>(Answer.Known(emptyList())) { found, pull ->
        found.flatMap { reviews -> newReview(pull, state).map { reviews + listOfNotNull(it) } }
    }

private fun GitHubReader.newReview(pull: Int, state: TicketState): Answer<Review?> =
    pullRequest(pull).flatMap { content ->
        comments(pull).flatMap { newCiReview(pull, content.copy(comments = Connection(it)), state) }
    }

internal fun newCiReview(pull: Int, content: PullRequest, state: TicketState): Answer<Review?> =
    content.ciSummary.ifPresent { summary ->
        val last = state.lastOfCi(pull)
        when {
            last?.head == summary.head && last.ci?.isOf(summary) == true -> Answer.Known(null)
            !content.threads.isComplete ->
                Answer.Missing("GitHub did not list all threads of pull request #$pull")
            else -> Answer.Known(reviewOf(summary, content, last, state, pull))
        }
    }

private fun reviewOf(summary: CiSummary, content: PullRequest, last: Review?, state: TicketState, pull: Int): Review {
    val reported = (state.pastReviews + state.reviews).flatMap { it.found }.map { it.comment }
    val new = content.defectComments.filterNot { it.anchor in reported }
    val isBack =
        summary.isMarkedRepeated || summary.defects > new.size ||
            (last != null && last.defects > 0 && last.head == summary.head)
    return Review(
        summary.head,
        CiNumber(pull, summary.numberAfter(last?.ci), summary.anchor, summary.number),
        summary.defects,
        isRepeated = summary.defects > 0 && last in state.reviews && isBack,
        text = new.joinToString("\n") { "- ${listOfNotNull(it.place, it.body).joinToString(": ")}" },
        found = new.map { Defect(it.place, it.anchor) },
    )
}

private fun CiNumber.isOf(other: CiSummary): Boolean = summary == other.anchor && numberInSummary == other.number

private fun CiSummary.numberAfter(last: CiNumber?): Long {
    val seen = last?.takeIf { it.summary == anchor && it.numberInSummary < number }?.numberInSummary ?: 0
    return (last?.number ?: 0L) + number - seen
}
