package dev.pmcb.dispatch.state

import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.GitHubReader
import dev.pmcb.dispatch.github.WrittenComment
import dev.pmcb.dispatch.github.flatMap
import dev.pmcb.dispatch.github.ifPresent
import dev.pmcb.dispatch.github.isDefect
import dev.pmcb.dispatch.github.map
import kotlinx.serialization.Serializable

private const val MARKER = "<!-- claude-review -->"
private val headFormat = Regex("^<!-- claude-review-head: ([0-9a-f]{40}) .*-->$")
private val historyFormat = Regex("^<!-- claude-review-history: ([0-9]+) ([0-9]+) .*-->$")
private val countFormat = Regex("^- DEFECT: ([0-9]+)$")
private val statusFormat = Regex("^\\*\\*Review (running|incomplete)\\*\\* at ")
private val traces = listOf("<!-- claude-review-", "**Verdict: ")
private val none = Answer.Known(null)
private val String.anchor get() = substringAfterLast('#')

@Serializable
internal data class CiReview(
    val pullRequest: Int,
    val number: Long,
    val numberOfCi: Int,
    val summary: String,
    val defects: List<String>,
)

private class Summary(val url: String, val head: String, val number: Int, val defects: Int, val isRepeated: Boolean) {
    fun isOf(review: Review?): Boolean =
        review?.ci?.summary?.anchor == url.anchor && review.ci.numberOfCi == number && review.head == head

    fun numberAfter(last: CiReview?): Long {
        val seen = last?.takeIf { it.summary.anchor == url.anchor && it.numberOfCi < number }?.numberOfCi ?: 0
        return (last?.number ?: 0L) + number - seen
    }
}

internal fun GitHubReader.newReviews(pulls: List<Int>, state: TicketState): Answer<List<Review>> =
    pulls.sorted().fold<Int, Answer<List<Review>>>(Answer.Known(emptyList())) { found, pull ->
        found.flatMap { reviews -> newReview(pull, state).map { reviews + listOfNotNull(it) } }
    }

private fun GitHubReader.newReview(pull: Int, state: TicketState): Answer<Review?> =
    comments(pull).flatMap { comments ->
        summaryOf(pull, comments).ifPresent { summary ->
            val last = state.lastOfCi(pull)
            if (summary.isOf(last)) return@ifPresent none
            val known = (state.pastReviews + state.reviews).flatMap { it.ci?.defects.orEmpty() }.map { it.anchor }
            defectsOn(pull, comments).map { all ->
                val new = all.filterKeys { it.anchor !in known }
                val ci = CiReview(pull, summary.numberAfter(last?.ci), summary.number, summary.url, new.keys.toList())
                val text = new.entries.joinToString("\n") { (url, body) -> "- $url: $body" }
                Review(summary.head, ci, summary.defects, isRepeated = summary.isRepeated, text)
            }
        }
    }

private fun summaryOf(pull: Int, comments: List<WrittenComment>): Answer<Summary?> {
    val comment = comments.firstOrNull { it.isByReview && it.body.startsWith(MARKER) } ?: return none
    val lines = comment.body.lines().drop(1)
    val head = lines.firstOrNull()?.let(headFormat::find)?.groupValues?.last()
    if (head == null && traces.none { it in comment.body.removePrefix(MARKER) }) return none
    val record = lines.getOrNull(1)?.takeIf { it.startsWith("<!--") }
    val (number, defects) =
        if (record == null) {
            val blocking = if (lines.firstOrNull()?.endsWith(" 0 -->") == true) 0 else 1
            val count = lines.mapNotNull(countFormat::find).lastOrNull()?.groupValues?.last()?.toIntOrNull()
            1 to (count ?: blocking.takeIf { lines.any(statusFormat::containsMatchIn) })
        } else {
            val numbers = historyFormat.find(record)?.groupValues?.map { it.toIntOrNull() }
            numbers?.getOrNull(1) to numbers?.getOrNull(2)
        }
    if (head == null || number == null || defects == null) {
        return Answer.Missing("the summary of the review on pull request #$pull cannot be read")
    }
    val isRepeated = defects > 0 && record?.endsWith(" repeated-defect -->") == true
    return Answer.Known(Summary(comment.url, head, number, defects, isRepeated = isRepeated))
}

private fun GitHubReader.defectsOn(pull: Int, comments: List<WrittenComment>): Answer<Map<String, String>> =
    pullRequest(pull).flatMap { content ->
        if (!content.threads.isComplete) {
            return@flatMap Answer.Missing("GitHub did not list all threads of pull request #$pull")
        }
        val inThreads =
            content.threads.nodes.flatMap { thread -> thread.first.nodes.map { thread.place to it } }
                .filter { (_, comment) -> comment.isByReview && isDefect(comment.body) }
                .map { (place, comment) -> comment.url to "$place: ${comment.body}" }
        val onPull = comments.filter { it.isByReview && isDefect(it.body) }.map { it.url to it.body }
        Answer.Known((inThreads + onPull).toMap())
    }
