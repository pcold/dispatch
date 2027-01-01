package dev.pmcb.dispatch.github

private val headFormat = Regex("^<!-- claude-review-head: ([0-9a-f]{40}) .*-->$")
private val historyFormat = Regex("^<!-- claude-review-history: ([0-9]+) ([0-9]+) .*-->$")
private val defectsFormat = Regex("- DEFECT: ([0-9]+)")
private val statusFormat = Regex("^\\*\\*Review (running|incomplete)\\*\\* at ")
private val traces = listOf("<!-- claude-review-", "**Verdict: ")

internal data class CiSummary(
    val anchor: String,
    val head: String,
    val number: Int,
    val defects: Int,
    val isMarkedRepeated: Boolean,
)

internal data class DefectComment(val place: String?, val url: String, val body: String) {
    val anchor: String get() = url.anchor
}

internal val PullRequest.ciSummary: Answer<CiSummary?>
    get() {
        val comment = comments.nodes.firstOrNull { it.isCiSummary } ?: return Answer.Known(null)
        val lines = comment.body.lines().drop(1)
        val head = lines.firstOrNull()?.let(headFormat::find)?.groupValues?.last()
        if (head == null && traces.none { trace -> lines.any { trace in it } }) return Answer.Known(null)
        val history = lines.getOrNull(1)?.takeIf { it.startsWith("<!--") }
        val (number, defects) =
            if (history == null) {
                1 to defectsIn(lines)
            } else {
                val numbers = historyFormat.find(history)?.groupValues?.map { it.toIntOrNull() }
                numbers?.getOrNull(1) to numbers?.getOrNull(2)
            }
        if (head == null || number == null || defects == null) {
            return Answer.Missing("the summary of the review cannot be read: ${comment.url}")
        }
        val isMarkedRepeated = history?.endsWith(" repeated-defect -->") == true
        return Answer.Known(CiSummary(comment.url.anchor, head, number, defects, isMarkedRepeated = isMarkedRepeated))
    }

internal val PullRequest.defectComments: List<DefectComment>
    get() =
        threads.nodes.flatMap { thread -> thread.first.nodes.mapNotNull { defectIn(it, thread.place) } } +
            comments.nodes.mapNotNull { defectIn(it, place = null) }

private val String.anchor: String get() = substringAfterLast('#')

private fun defectsIn(lines: List<String>): Int? {
    val count = lines.mapNotNull(defectsFormat::matchEntire).lastOrNull()
    return when {
        count != null -> count.groupValues.last().toIntOrNull()
        lines.any(statusFormat::containsMatchIn) -> if (lines.firstOrNull()?.endsWith(" 0 -->") == true) 0 else 1
        else -> null
    }
}

private fun defectIn(comment: Comment, place: String?): DefectComment? {
    val (ownPlace, severity) = findingFormat.find(comment.body)?.destructured ?: return null
    return DefectComment(place ?: ownPlace.ifEmpty { null }, comment.url, comment.body)
        .takeIf { comment.isByReview && severity == DEFECT }
}
