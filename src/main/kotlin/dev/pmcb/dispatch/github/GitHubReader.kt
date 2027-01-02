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
    fun isOf(ticket: String): Boolean = title.startsWith("$ticket:") || isBranchOf(ticket, branch)
}

internal fun isBranchOf(ticket: String, branch: String): Boolean = branch.contains("/$ticket-", ignoreCase = true)

@Serializable
private data class Commented(val comments: List<Comment>)

@Serializable
private data class Activity(val timestamp: Instant)

internal class GitHubReader(private val runner: ProcessRunner, private val settings: Settings) {
    private val answered = mutableMapOf<List<String>, Outcome>()
    private val repositoryFields by lazy {
        val (owner, name) = settings[Setting.GH_REPO].split('/')
        listOf("-f", "owner=$owner", "-f", "repo=$name")
    }

    fun pullRequest(number: Int): Answer<PullRequest> {
        val variables = repositoryFields + listOf("-F", "pr=$number", "-f", "query=$PULL_REQUEST_QUERY")
        return answerOf(listOf("api", "graphql", "--paginate") + variables, ::pullRequestOf)
    }

    fun unmergedPullsOf(ticket: String): Answer<List<Int>> {
        val words = listOf("api", "graphql", "--paginate") + repositoryFields + listOf("-f", "query=$UNMERGED_QUERY")
        return answerOf(words) { output ->
            val pages = pagesOf<ListPage>(output).map { it.data.repository.pullRequests }
            require(pages.lastOrNull()?.pageInfo?.hasNextPage == false) { "a page of the pull requests is missing" }
            pages.flatMap { it.nodes }.filter { !it.isFork && isBranchOf(ticket, it.branch) }.map { it.number }
        }
    }

    fun comments(number: Int): Answer<List<Comment>> =
        answerOf(viewOf(number)) { gitHubJson.decodeFromString<Commented>(it).comments }

    fun ownComments(number: Int): Answer<List<OwnComment>> {
        answered.keys.removeAll { it == viewOf(number) || "pr=$number" in it }
        return comments(number).map { all -> all.filter { it.viewerDidAuthor }.map { OwnComment(it.url, it.body) } }
    }

    private fun viewOf(number: Int): List<String> =
        listOf("pr", "view", "$number", "-R", settings[Setting.GH_REPO], "--json", "comments")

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
private inline fun <reified T> pagesOf(output: String): List<T> =
    gitHubJson.decodeToSequence<T>(output.byteInputStream(), DecodeSequenceMode.WHITESPACE_SEPARATED).toList()

private fun pullRequestOf(output: String): PullRequest {
    val pages = pagesOf<Page>(output).map { it.data.repository.pullRequest }
    val last = requireNotNull(pages.lastOrNull()) { "no page" }
    val threads = pages.flatMap { it.threads.nodes }
    return last.copy(threads = Connection(threads, maxOf(threads.size, last.threads.totalCount)))
}
