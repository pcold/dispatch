package dev.pmcb.dispatch.github

private const val PULL_REQUEST = "pull request"
private const val DEFECT = "DEFECT"
private const val NIT = "NIT"
private val findingFormat = Regex("""(?d)^(?:`(.+?:[0-9]+)` )?\*\*(.+?)\*\* (?:\[([a-z]+)] )?""")
private val verdictFormat = Regex("""\*\*Verdict: ([A-Z ]+)\*\* at `([0-9a-f]{7,40})`""")
private val countFormat = Regex("""- (.+): \s*0*[1-9][0-9]*\s*""")
private val historyFormat = Regex("^<!-- claude-review-history: ([0-9]+) ")
private val commitName = Regex("""(?U)\b[0-9a-f]{7,40}\b""")
private val noChange = Regex("""(?U)^$WORKER_MARK No change: *\S""")
private val deferral = Regex("""(?U)^$WORKER_MARK Deferred to [A-Z][A-Z0-9]*-[0-9]+: *\S""")
private val lineBreak = Regex("\r?\n")

internal data class Finding(
    val severity: String,
    val category: String,
    val place: String,
    val url: String,
    val blocks: Boolean,
    val isAddressed: Boolean,
)

internal data class PersonComment(val place: String, val url: String)

internal data class NitThread(val id: String, val isAnswered: Boolean)

internal data class Verdict(val text: String, val commit: String, val url: String)

internal class Findings(pull: PullRequest, private val labels: List<String>, private val defersNits: Boolean) {
    private val commits = pull.commits.nodes.map { it.commit }.filter { it.parents.totalCount < 2 }
    private val workerComments = pull.comments.nodes.filter { it.isByWorker && !it.isRecord }
    private val summary =
        pull.comments.nodes.filter { it.isByReview && it.body.startsWith("<!-- claude-review -->") }
            .flatMap { comment -> comment.body.split(lineBreak).map { it to comment.url } }
    private val lines = summary.map { (line, _) -> line }
    private val unresolved = pull.threads.nodes.filterNot { it.isResolved }
    private val minor = unresolved.filter { findingOf(it)?.blocks == false }

    val all: List<Finding> = pull.threads.nodes.mapNotNull(::findingOf) + pull.comments.nodes.mapNotNull(::findingOf)
    val nits: List<NitThread> =
        minor.filter { it.isLeftToEngine }.map { NitThread(it.id, isAnswered = it.lastComment?.isByWorker == true) }
    val openThreads: Int = unresolved.count { findingOf(it) == null } + minor.count { !it.isLeftToEngine }
    val unanswered: List<PersonComment> =
        unresolved.flatMap { thread -> thread.unanswered.map { PersonComment(thread.place, it.url) } } +
            (pull.comments.nodes + pull.reviews.nodes)
                .filter { comment -> comment.isByPerson && workerComments.none { it.linksTo(comment) } }
                .map { PersonComment(PULL_REQUEST, it.url) }
    val blockingVerdict: Verdict? =
        summary.mapNotNull { (line, url) -> verdictOf(line, url) }.lastOrNull()
            ?.takeIf { it.text == "BLOCK" && pull.head.startsWith(it.commit) }
    val reviews: Long =
        lines.firstNotNullOfOrNull { historyFormat.find(it)?.destructured?.component1()?.toLongOrNull() }
            ?: if (lines.any { it.startsWith("<!-- claude-review-head: ") }) 1 else 0
    val hasUnread: Boolean = !pull.comments.isComplete || !pull.reviews.isComplete
    val hasLostFindings: Boolean =
        all.none { it.blocks } && lines.any { countFormat.matchEntire(it)?.destructured?.component1() in labels }

    private fun findingOf(thread: ReviewThread): Finding? =
        thread.first.nodes.firstOrNull()?.let {
            findingOf(it, thread.place, isClosed = thread.isResolved, thread.lastComment)
        }

    private fun findingOf(comment: Comment): Finding? {
        val answer = workerComments.lastOrNull { it.linksTo(comment) }
        return findingOf(comment, place = null, isClosed = comment.minimizedReason == "resolved", answer)
    }

    private fun findingOf(comment: Comment, place: String?, isClosed: Boolean, answer: Comment?): Finding? {
        val match = findingFormat.find(comment.body)?.takeIf { comment.isByReview } ?: return null
        val (ownPlace, severity, category) = match.destructured
        if (severity !in labels && severity != NIT) return null
        val later = commits.filter { it.committedDate > comment.createdAt }
        val isAddressed =
            (isClosed && (severity != DEFECT || later.isNotEmpty())) ||
                (answer != null && answer.isByWorker && settles(answer.body, severity, later))
        val at = place ?: ownPlace.ifEmpty { PULL_REQUEST }
        return Finding(severity, category, at, comment.url, blocks = severity in labels, isAddressed = isAddressed)
    }

    private fun settles(answer: String, severity: String, later: List<Commit>): Boolean =
        commitName.findAll(answer).any { name -> later.any { it.oid.startsWith(name.value) } } ||
            (severity != DEFECT && noChange in answer) ||
            (defersNits && severity == NIT && deferral in answer)
}

internal fun defectsOf(pull: PullRequest): List<String> {
    val inThreads = pull.threads.nodes.flatMap { thread -> thread.first.nodes.map { "${thread.place}: " to it } }
    return (inThreads + pull.comments.nodes.map { "" to it })
        .filter { (_, comment) -> comment.isByReview && severityOf(comment) == DEFECT }
        .map { (place, comment) -> place + comment.body }
}

private fun severityOf(comment: Comment): String? = findingFormat.find(comment.body)?.groupValues?.get(2)

private fun verdictOf(line: String, url: String): Verdict? =
    verdictFormat.matchEntire(line)?.destructured?.let { (text, commit) -> Verdict(text, commit, url) }
