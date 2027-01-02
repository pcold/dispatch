package dev.pmcb.dispatch.github

import dev.pmcb.dispatch.OwnComment
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.process.ProcessRunner
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.DecodeSequenceMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeToSequence
import kotlin.time.Instant

private const val LISTED_FIELDS =
    "number,title,state,headRefName,baseRefName,headRefOid,isDraft,isCrossRepository"

private val fullCommit = Regex("[0-9a-f]{40}")
private val gitHubJson =
    Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

@Serializable
internal data class ListedPullRequest(
    val number: Int,
    val title: String,
    val state: PullRequestState,
    @SerialName("headRefName") val branch: String,
    @SerialName("baseRefName") val base: String,
    @SerialName("headRefOid") val head: String,
    val isDraft: Boolean,
    @SerialName("isCrossRepository") val isFork: Boolean,
) {
    fun isOf(ticket: String): Boolean = title.startsWith("$ticket:") || branch.contains("/$ticket-", ignoreCase = true)
}

@Serializable
private data class Commented(val comments: List<Written>) {
    @Serializable
    data class Written(val viewerDidAuthor: Boolean, val url: String, val body: String)
}

@Serializable
private data class Activity(val timestamp: Instant)

@Serializable
private data class Comparison(
    @SerialName("merge_base_commit") val mergeBase: Commit,
) {
    @Serializable
    data class Commit(val sha: String)
}

internal class GitHubReader(private val runner: ProcessRunner, private val settings: Settings) {
    private val answered = mutableMapOf<List<String>, Outcome>()

    fun pullRequest(number: Int): Answer<PullRequest> {
        val repository = settings[Setting.GH_REPO]
        val variables =
            listOf(
                "-f", "owner=${repository.substringBefore('/')}",
                "-f", "repo=${repository.substringAfter('/')}",
                "-F", "pr=$number",
                "-f", "query=$PULL_REQUEST_QUERY",
            )
        return answerOf(listOf("api", "graphql", "--paginate") + variables, ::pullRequestOf)
    }

    fun ownComments(number: Int): Answer<List<OwnComment>> {
        val words = listOf("pr", "view", "$number", "-R", settings[Setting.GH_REPO], "--json", "comments")
        answered.remove(words)
        return answerOf(words) { output ->
            gitHubJson.decodeFromString<Commented>(output).comments
                .filter { it.viewerDidAuthor }.map { OwnComment(it.url, it.body) }
        }
    }

    fun openPullRequests(): Answer<List<ListedPullRequest>> =
        list("--state", "open", "--limit", "1000") { listed -> listed.filterNot { it.isFork } }

    fun currentOf(branch: String): Answer<ListedPullRequest?> =
        list("--head", branch, "--state", "all") { listed ->
            listOf(PullRequestState.OPEN, PullRequestState.MERGED, PullRequestState.CLOSED)
                .firstNotNullOfOrNull { state -> listed.find { it.state == state && !it.isFork } }
        }

    fun lastPush(branch: String): Answer<Instant?> {
        val path = "repos/${settings[Setting.GH_REPO]}/activity"
        val words = listOf("api", "-X", "GET", path, "-f", "ref=refs/heads/$branch", "-F", "per_page=1")
        return answerOf(words) { gitHubJson.decodeFromString<List<Activity>>(it).firstOrNull()?.timestamp }
    }

    fun mergeBase(head: String): Answer<String> {
        val range = "${settings[Setting.BASE_BRANCH]}...$head"
        val words = listOf("api", "repos/${settings[Setting.GH_REPO]}/compare/$range?per_page=1&page=2")
        return answerOf(words) { output ->
            gitHubJson.decodeFromString<Comparison>(output).mergeBase.sha
                .also { require(fullCommit.matches(it)) { "the merge base is not a full commit" } }
        }
    }

    fun numbersOf(ticket: String): Answer<List<Int>> {
        val branch = branchStartOf(ticket)
        return list("--state", "all", "--limit", "100", "--search", "head:$branch") { listed ->
            listed.filter { !it.isFork && it.branch.startsWith(branch) }.map { it.number }
        }
    }

    fun isMerged(ticket: String): Answer<Boolean> {
        val recent = isMerged(ticket, "sort:updated-desc", limit = 200)
        if (recent == Answer.Known(true)) return recent
        val older = isMerged(ticket, "(\"$ticket\" OR head:${branchStartOf(ticket)})", limit = 100)
        return if (older == Answer.Known(false)) recent else older
    }

    fun reviewHistory(): Answer<List<PastFinding>> {
        val start = "${settings[Setting.BRANCH_PREFIX]}/"
        val search = "repo:${settings[Setting.GH_REPO]} is:pr head:$start sort:created-desc"
        val words = listOf("api", "graphql", "-f", "search=$search", "-f", "query=$REVIEW_HISTORY_QUERY")
        return answerOf(words) { output ->
            gitHubJson.decodeFromString<HistoryPage>(output).data.search.nodes
                .filter { !it.isFork && it.branch.startsWith(start) }
                .flatMap { it.findings(settings[Setting.FINDING_LABELS]) }
        }
    }

    private fun branchStartOf(ticket: String) = "${settings[Setting.BRANCH_PREFIX]}/${ticket.lowercase()}-"

    private fun isMerged(ticket: String, search: String, limit: Int): Answer<Boolean> {
        val base = settings[Setting.BASE_BRANCH]
        return list("--state", "merged", "--base", base, "--limit", "$limit", "--search", search) { listed ->
            listed.any { it.isOf(ticket) }
        }
    }

    private fun <T> list(vararg filters: String, read: (List<ListedPullRequest>) -> T): Answer<T> {
        val words = listOf("pr", "list", "-R", settings[Setting.GH_REPO], *filters, "--json", LISTED_FIELDS)
        return answerOf(words) { output -> read(gitHubJson.decodeFromString(output)) }
    }

    @Suppress("CaughtExceptionLogging") // -- the caller logs the reason
    private fun <T> answerOf(words: List<String>, read: (String) -> T): Answer<T> {
        val outcome = answered[words] ?: runner.run(Command(listOf("gh") + words))
        if (!outcome.succeeded) return Answer.Missing(outcome.refusal)
        answered[words] = outcome
        return try {
            Answer.Known(read(outcome.output))
        } catch (unreadable: IllegalArgumentException) {
            Answer.Missing("gh printed an unreadable answer: ${unreadable.message?.substringBefore('\n')}")
        }
    }
}

internal val Outcome.refusal: String get() = errors.trim().ifEmpty { "gh gave no reason" }

@OptIn(ExperimentalSerializationApi::class)
private fun pullRequestOf(output: String): PullRequest {
    val pages =
        gitHubJson.decodeToSequence<Page>(output.byteInputStream(), DecodeSequenceMode.WHITESPACE_SEPARATED)
            .map { it.data.repository.pullRequest }.toList()
    val first = requireNotNull(pages.firstOrNull()) { "no page" }
    return first.copy(threads = Connection(pages.flatMap { it.threads.nodes }))
}
