package dev.pmcb.dispatch.state

import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.GitHubReader
import dev.pmcb.dispatch.github.PullRequest
import dev.pmcb.dispatch.github.WrittenComment
import dev.pmcb.dispatch.github.flatMap
import dev.pmcb.dispatch.github.ifPresent
import dev.pmcb.dispatch.github.isDefect
import dev.pmcb.dispatch.github.map

private const val MARKER = "<!-- claude-review -->"
private val headFormat = Regex("^<!-- claude-review-head: ([0-9a-f]{40}) .*-->$")
private val historyFormat = Regex("^<!-- claude-review-history: ([0-9]+) ([0-9]+) .*-->$")
private val countFormat = Regex("^- DEFECT: ([0-9]+)$")
private val traces = listOf("<!-- claude-review-", "**Verdict: ")
private val none = Answer.Known(null)

private data class Summary(val head: String, val number: Int, val defects: Int, val isRepeated: Boolean)

internal fun GitHubReader.newReviews(pulls: List<Int>, state: TicketState): Answer<List<Review>> =
    pulls.sorted().fold<Int, Answer<List<Review>>>(Answer.Known(emptyList())) { found, pull ->
        found.flatMap { reviews -> newReview(pull, state).map { reviews + listOfNotNull(it) } }
    }

private fun GitHubReader.newReview(pull: Int, state: TicketState): Answer<Review?> =
    comments(pull).flatMap { comments ->
        summaryOf(pull, comments).ifPresent { summary ->
            val last = state.lastOfCi(pull)
            val lastNumber = last?.ci?.number ?: 0
            if (summary.number <= lastNumber && summary.head == last?.head) return@ifPresent none
            val number = maxOf(summary.number, lastNumber + 1)
            defectsOf(pull, comments, state).map {
                Review(summary.head, CiNumber(pull, number), summary.defects, isRepeated = summary.isRepeated, it)
            }
        }
    }

private fun summaryOf(pull: Int, comments: List<WrittenComment>): Answer<Summary?> {
    val body = comments.firstOrNull { it.isByReview && it.body.startsWith(MARKER) }?.body ?: return none
    val lines = body.lines().drop(1)
    val head = lines.firstOrNull()?.let(headFormat::find)?.groupValues?.last()
    if (head == null && traces.none { it in body.removePrefix(MARKER) }) return none
    val record = lines.getOrNull(1)?.takeIf { it.startsWith("<!--") }
    val (number, defects) =
        if (record == null) {
            1 to lines.mapNotNull(countFormat::find).lastOrNull()?.groupValues?.last()?.toIntOrNull()
        } else {
            val numbers = historyFormat.find(record)?.groupValues?.map { it.toIntOrNull() }
            numbers?.getOrNull(1) to numbers?.getOrNull(2)
        }
    if (head == null || number == null || defects == null) {
        return Answer.Missing("the summary of the review on pull request #$pull cannot be read")
    }
    val isRepeated = defects > 0 && record?.endsWith(" repeated-defect -->") == true
    return Answer.Known(Summary(head, number, defects, isRepeated = isRepeated))
}

private fun GitHubReader.defectsOf(pull: Int, comments: List<WrittenComment>, state: TicketState): Answer<String> =
    pullRequest(pull).flatMap { content ->
        if (!content.threads.isComplete) {
            return@flatMap Answer.Missing("GitHub did not list all threads of pull request #$pull")
        }
        val known = (state.pastReviews + state.reviews).flatMap { it.text.lines() }
        val inThreads = defectsIn(content)
        val onPull = comments.filter { it.isByReview && isDefect(it.body) }.map { "- ${it.url}: " to it.body }
        Answer.Known(
            (inThreads + onPull).filter { (start, _) -> known.none { it.startsWith(start) } }
                .joinToString("\n") { (start, body) -> start + body },
        )
    }

private fun defectsIn(pull: PullRequest): List<Pair<String, String>> =
    pull.threads.nodes.flatMap { thread -> thread.first.nodes.map { thread to it } }
        .filter { (_, comment) -> comment.isByReview && isDefect(comment.body) }
        .map { (thread, comment) -> "- ${comment.url}: " to "${thread.place}: ${comment.body}" }
