package dev.pmcb.dispatch.github

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

internal const val REVIEW_HISTORY_QUERY =
    $$"""
    query($search: String!) { search(query: $search, type: ISSUE, first: 50) { nodes { ... on PullRequest {
      number headRefName isCrossRepository
      reviewThreads(last: 50) { nodes { comments(first: 1) { nodes { $${COMMENT_FIELDS} } } } }
      comments(last: 50) { nodes { $${COMMENT_FIELDS} } }
    } } } }
    """

internal data class PastFinding(
    val pull: Int,
    val severity: String,
    val category: CategoryTag?,
    val url: String,
    val createdAt: Instant,
)

@Serializable
internal data class HistoryPage(val data: Data) {
    @Serializable
    data class Data(val search: Connection<ReviewedPullRequest>)
}

@Serializable
internal data class ReviewedPullRequest(
    val number: Int,
    @SerialName("headRefName") val branch: String,
    @SerialName("isCrossRepository") val isFork: Boolean,
    @SerialName("reviewThreads") private val threads: Connection<Thread>,
    private val comments: Connection<Comment>,
) {
    fun findings(labels: List<String>): List<PastFinding> =
        (threads.nodes.mapNotNull { it.comments.nodes.firstOrNull() } + comments.nodes).mapNotNull { comment ->
            comment.findingTag(labels)?.let { tag ->
                PastFinding(number, tag.severity, tag.category, comment.url, comment.createdAt)
            }
        }

    @Serializable
    data class Thread(val comments: Connection<Comment>)
}
