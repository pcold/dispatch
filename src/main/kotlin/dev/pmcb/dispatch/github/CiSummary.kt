package dev.pmcb.dispatch.github

private const val HISTORY = "<!-- claude-review-history: "
private val headFormat = Regex("^<!-- claude-review-head: ([0-9a-f]{40}) ")
private val historyFormat = Regex("^$HISTORY([0-9]+) ")
private val defectsFormat = Regex("- DEFECT: ([0-9]+)")

internal data class CiSummary(
    val head: String,
    val number: Int,
    val defects: Int,
    val isMarkedRepeated: Boolean,
    val isFinished: Boolean,
)

internal data class DefectComment(val place: String?, val url: String, val body: String) {
    val anchor: String get() = url.substringAfterLast('#')
}

internal val PullRequest.ciSummary: CiSummary?
    get() {
        val lines = comments.nodes.firstOrNull { it.isCiSummary }?.body?.lines().orEmpty()
        val head = lines.firstNotNullOfOrNull { headFormat.find(it) }?.groupValues?.last() ?: return null
        val history = lines.firstOrNull(historyFormat::containsMatchIn)
        val verdict = lines.mapNotNull { verdictOf(it, url = "") }.lastOrNull()
        return CiSummary(
            head = head,
            number = history?.let(historyFormat::find).number ?: 1,
            defects = lines.mapNotNull(defectsFormat::matchEntire).lastOrNull().number ?: 0,
            isMarkedRepeated = history?.endsWith(" repeated-defect -->") == true,
            isFinished = verdict != null && head.startsWith(verdict.commit),
        )
    }

internal val PullRequest.defectComments: List<DefectComment>
    get() =
        threads.nodes.flatMap { thread -> thread.first.nodes.mapNotNull { defectIn(it, thread.place) } } +
            comments.nodes.mapNotNull { defectIn(it, place = null) }

private val MatchResult?.number: Int? get() = this?.let { it.groupValues.last().toIntOrNull() ?: Int.MAX_VALUE }

private fun defectIn(comment: Comment, place: String?): DefectComment? {
    val (ownPlace, severity) = findingFormat.find(comment.body)?.destructured ?: return null
    return DefectComment(place ?: ownPlace.ifEmpty { null }, comment.url, comment.body)
        .takeIf { comment.isByReview && severity == DEFECT }
}
