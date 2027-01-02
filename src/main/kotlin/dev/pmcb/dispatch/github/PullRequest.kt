package dev.pmcb.dispatch.github

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

internal const val WORKER_MARK = "🤖 dispatch:"
internal const val RECORD_HEADER = "$WORKER_MARK Record of the engine. Do not edit or delete it."
private val writers = setOf("OWNER", "MEMBER", "COLLABORATOR")
private val silentStates = setOf("PENDING", "APPROVED", "DISMISSED")
private val anchorFormat = Regex("(issuecomment-|discussion_r|pullrequestreview-)[0-9]+")
internal const val COMMENT_FIELDS =
    "author { login __typename } authorAssociation viewerDidAuthor createdAt url minimizedReason body"

internal const val PULL_REQUEST_QUERY =
    $$"""
    query($owner: String!, $repo: String!, $pr: Int!, $endCursor: String) {
      repository(owner: $owner, name: $repo) { pullRequest(number: $pr) {
        state isDraft headRefName headRefOid isCrossRepository mergeStateStatus mergeable body bodyHTML
        labels(first: 100) { totalCount nodes { name } }
        timelineItems(last: 20, itemTypes: [READY_FOR_REVIEW_EVENT, CONVERT_TO_DRAFT_EVENT]) { nodes { __typename
          ... on ReadyForReviewEvent { createdAt actor { login __typename } }
          ... on ConvertToDraftEvent { createdAt actor { login __typename } }
        } }
        labelEvents: timelineItems(last: 100, itemTypes: [LABELED_EVENT, UNLABELED_EVENT]) { nodes { __typename
          ... on LabeledEvent { createdAt actor { login __typename } }
          ... on UnlabeledEvent { createdAt actor { login __typename } }
        } }
        reviewThreads(first: 100, after: $endCursor) { pageInfo { hasNextPage endCursor } nodes {
          id isResolved resolvedBy { login } path line originalLine
          first: comments(first: 1) { nodes { $${COMMENT_FIELDS} } }
          last: comments(last: 20) { nodes { state sentAt: publishedAt $${COMMENT_FIELDS} } }
        } }
        comments(last: 100) { totalCount nodes { $${COMMENT_FIELDS} } }
        reviews(last: 100) { totalCount nodes { state sentAt: submittedAt $${COMMENT_FIELDS} } }
        fixes: commits(last: 100) { nodes { commit { oid committedDate parents { totalCount } } } }
        commits(last: 1) { nodes { commit { oid
          status { context(name: "$${OWN_STATUS}") { context state createdAt description } }
          statusCheckRollup { contexts(first: 100) { totalCount nodes {
          ... on CheckRun { name status conclusion startedAt
            checkSuite { app { slug } workflowRun { event workflow { name } } } }
          ... on StatusContext { context state createdAt description }
        } } } } } }
      } }
    }
    """

@Serializable
internal data class Page(val data: Data) {
    @Serializable
    data class Data(val repository: Repository)

    @Serializable
    data class Repository(val pullRequest: PullRequest)
}

@Serializable
internal data class Connection<out T>(val nodes: List<T>, val totalCount: Int = nodes.size) {
    val isComplete: Boolean get() = totalCount <= nodes.size
}

internal enum class PullRequestState { OPEN, MERGED, CLOSED }

internal enum class Mergeable { MERGEABLE, CONFLICTING, UNKNOWN }

@Serializable
internal data class PullRequest(
    val state: PullRequestState,
    val isDraft: Boolean,
    @SerialName("headRefName") val branch: String,
    @SerialName("headRefOid") val head: String,
    @SerialName("isCrossRepository") val isFork: Boolean,
    val mergeable: Mergeable = Mergeable.UNKNOWN,
    @SerialName("mergeStateStatus") val mergeState: String,
    @SerialName("body") val description: String,
    @SerialName("bodyHTML") val descriptionHtml: String,
    val labels: Connection<Label>,
    @SerialName("timelineItems") private val marks: Connection<Mark>,
    private val labelEvents: Connection<Mark> = Connection(emptyList()),
    @SerialName("reviewThreads") val threads: Connection<ReviewThread>,
    val comments: Connection<Comment>,
    val reviews: Connection<Comment> = Connection(emptyList()),
    @SerialName("fixes") val commits: Connection<CommitNode<Commit>>,
    @SerialName("commits") private val checked: Connection<CommitNode<CheckedCommit>>,
) {
    val readyMarks: List<Mark> get() = marks.nodes.filter { it.isReady }
    val lastMark: Mark? get() = marks.nodes.lastOrNull()
    val lastPersonComment: Instant?
        get() =
            (comments.nodes + reviews.nodes + threads.nodes.flatMap { it.last.nodes })
                .filter { it.isByPerson }.maxOfOrNull { it.sentAt ?: it.createdAt }
    val lastLabelChange: Instant? get() = labelEvents.nodes.lastByPerson
    val lastPersonReady: Instant? get() = readyMarks.lastByPerson
    val lastApproval: Instant?
        get() = reviews.nodes.filter { it.isApprovalByPerson }.maxOfOrNull { it.sentAt ?: it.createdAt }
    val threadsResolvedByPerson: Int get() = threads.nodes.count { it.isResolvedByPerson }
    val checks: Checks get() = Checks(checked.nodes.lastOrNull()?.commit)
}

@Serializable
internal data class Label(val name: String)

@Serializable
internal data class Actor(
    val login: String,
    @SerialName("__typename") val type: String,
) {
    val isPerson: Boolean get() = type == "User"
}

@Serializable
internal data class Mark(
    @SerialName("__typename") private val type: String,
    @SerialName("createdAt") val at: Instant,
    val actor: Actor?,
) {
    val isReady: Boolean get() = type == "ReadyForReviewEvent"
}

private val List<Mark>.lastByPerson: Instant? get() = filter { it.actor?.isPerson == true }.maxOfOrNull { it.at }

@Serializable
internal data class Resolver(val login: String)

@Serializable
internal data class ReviewThread(
    val id: String,
    val isResolved: Boolean,
    val path: String,
    val line: Int?,
    val originalLine: Int?,
    val first: Connection<Comment>,
    val last: Connection<Comment>,
    private val resolvedBy: Resolver? = null,
) {
    val isResolvedByPerson: Boolean get() = isResolved && resolvedBy?.login?.endsWith("[bot]") == false
    val place: String get() = listOfNotNull(path, line ?: originalLine).joinToString(":")
    val lastComment: Comment? get() = last.nodes.lastOrNull()
    val isLeftToEngine: Boolean get() = lastComment?.let { it.isByWorker || it.isByReview } == true
    val unanswered: List<Comment> get() = last.nodes.takeLastWhile { !it.isByWorker }.filter { it.isByPerson }
}

@JvmInline
@Serializable
internal value class CommentAnchor(val text: String) {
    init {
        require(anchorFormat.matches(text)) { "not the anchor of a comment" }
    }
}

internal fun anchorOf(url: String) = CommentAnchor(url.substringAfterLast('#'))

@Serializable
internal data class Comment(
    val author: Actor?,
    val authorAssociation: String?,
    val viewerDidAuthor: Boolean,
    val createdAt: Instant,
    val url: String,
    val minimizedReason: String?,
    val body: String,
    val state: String? = null,
    val sentAt: Instant? = null,
) {
    val isByReview: Boolean get() = author?.login == "github-actions"
    val isCiSummary: Boolean get() = isByReview && body.startsWith("<!-- claude-review -->")
    val isByWorker: Boolean get() = viewerDidAuthor && body.startsWith(WORKER_MARK)
    val isRecord: Boolean get() = isByWorker && body.startsWith(RECORD_HEADER)
    private val isByWriter: Boolean
        get() = author?.isPerson == true && authorAssociation in writers && !isByWorker
    val isByPerson: Boolean
        get() = isByWriter && minimizedReason.isNullOrEmpty() && body.isNotBlank() && state !in silentStates
    val isApprovalByPerson: Boolean get() = isByWriter && state == "APPROVED"

    fun linksTo(comment: Comment): Boolean =
        Regex("""(?U)${Regex.escape(anchorOf(comment.url).text)}\b""") in body
}

@Serializable
internal data class CommitNode<out T>(val commit: T)

@Serializable
internal data class Commit(val oid: String, val committedDate: Instant, val parents: Parents) {
    @Serializable
    data class Parents(val totalCount: Int)
}
