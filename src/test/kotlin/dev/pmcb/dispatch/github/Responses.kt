package dev.pmcb.dispatch.github

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.process.FakeProcessRunner
import dev.pmcb.dispatch.process.Outcome
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.JsonPrimitive

const val HEAD = "0123456789abcdef0123456789abcdef01234567"
const val FIX = "aaaaaaa1111111111111111111111111111111aa"
const val EARLY = "bbbbbbb2222222222222222222222222222222bb"
const val MERGE = "ccccccc3333333333333333333333333333333cc"
const val REVIEWED_AT = "2026-01-02T00:00:00Z"

class FakeGitHub(var answer: (List<String>) -> Outcome) {
    val runner = FakeProcessRunner(mapOf("gh" to { words -> answer(words) }))
    val calls: List<List<String>> get() = runner.commands.map { it.words }

    internal fun reader(vararg settings: Pair<Setting<*>, String>): GitHubReader =
        GitHubReader(runner, Settings(mapOf(Setting.GH_REPO to "example-owner/example-repo") + settings))

    internal fun writer(): GitHubWriter =
        GitHubWriter(runner, Settings(mapOf(Setting.GH_REPO to "example-owner/example-repo")))
}

fun answering(output: String) = FakeGitHub { Outcome(0, output) }

fun failing() = FakeGitHub { Outcome(1, errors = "HTTP 502: Bad Gateway\n") }

internal fun <T> Answer<T>.known(): T = shouldBeInstanceOf<Answer.Known<T>>().value

internal fun Answer<*>.missing(): String = shouldBeInstanceOf<Answer.Missing>().reason

internal fun pullRequest(vararg fields: Pair<String, String>): PullRequest =
    answering(page(*fields)).reader().pullRequest(7).known()

fun json(text: String?): String = JsonPrimitive(text).toString()

fun nodes(vararg nodes: String, total: Int = nodes.size): String =
    """{"totalCount":$total,"nodes":[${nodes.joinToString(",")}]}"""

fun page(vararg fields: Pair<String, String>): String {
    val defaults =
        mapOf(
            "state" to json("OPEN"),
            "isDraft" to "true",
            "headRefName" to json("dispatch/abc-1-x"),
            "headRefOid" to json(HEAD),
            "isCrossRepository" to "false",
            "mergeStateStatus" to json("CLEAN"),
            "mergeable" to json("MERGEABLE"),
            "body" to json("Text"),
            "bodyHTML" to json("<p>Text</p>"),
            "labels" to nodes(),
            "timelineItems" to nodes(),
            "reviewThreads" to nodes(),
            "comments" to nodes(),
            "reviews" to nodes(),
            "fixes" to nodes(commit(FIX, day = 3), commit(EARLY, day = 1), commit(MERGE, day = 3, parents = 2)),
            "commits" to checks(),
        )
    val pull = (defaults + fields).entries.joinToString(",") { (name, value) -> "\"$name\":$value" }
    return """{"data":{"repository":{"pullRequest":{$pull}}}}"""
}

fun commit(oid: String, day: Int, parents: Int = 1): String =
    """{"commit":{"oid":"$oid","committedDate":"2026-01-0${day}T00:00:00Z","parents":{"totalCount":$parents}}}"""

fun checks(vararg contexts: String, oid: String = HEAD, total: Int = contexts.size): String =
    nodes("""{"commit":{"oid":"$oid","statusCheckRollup":{"contexts":${nodes(*contexts, total = total)}}}}""")

fun checkRun(
    conclusion: String?,
    name: String = "test",
    status: String = "COMPLETED",
    at: String? = "2026-01-01T00:00:00Z",
    event: String = "pull_request",
): String =
    """{"name":"$name","status":"$status","conclusion":${json(conclusion)},""" +
        """"startedAt":${json(at)},"checkSuite":{"app":{"slug":"github-actions"},""" +
        """"workflowRun":{"event":"$event","workflow":{"name":"CI"}}}}"""

fun status(context: String, state: String, description: String? = null): String =
    """{"context":"$context","state":"$state","createdAt":"$REVIEWED_AT",""" +
        """"description":${json(description)}}"""

fun comment(
    body: String,
    id: String = "issuecomment-8",
    login: String? = "person",
    type: String = "User",
    association: String? = "MEMBER",
    mine: Boolean = false,
    minimized: String? = null,
    state: String? = null,
    sentAt: String? = null,
): String {
    val author = login?.let { """{"login":"$it","__typename":"$type"}""" }
    return """{"author":$author,"authorAssociation":${json(association)},"viewerDidAuthor":$mine,""" +
        """"createdAt":"$REVIEWED_AT","url":"${link(id)}","minimizedReason":${json(minimized)},""" +
        """"state":${json(state)},"sentAt":${json(sentAt)},"body":${json(body)}}"""
}

fun link(id: String) = "https://github.com/o/r/pull/7#$id"

fun engine(body: String, id: String = "issuecomment-9", mine: Boolean = true) =
    own("🤖 dispatch: $body", id, mine = mine)

fun own(body: String, id: String = "issuecomment-9", mine: Boolean = true) =
    comment(body, id, login = "owner", association = "OWNER", mine = mine)

fun review(body: String, id: String = "discussion_r1", minimized: String? = null) =
    comment(body, id, login = "github-actions", type = "Bot", association = "NONE", minimized = minimized)

fun thread(
    first: String?,
    vararg last: String,
    resolved: Boolean = false,
    line: Int? = 5,
    original: Int? = 4,
    id: String = "T0",
    resolvedBy: String? = null,
): String =
    """{"id":"$id","resolvedBy":${resolvedBy?.let { """{"login":"$it"}""" }},""" +
        """"isResolved":$resolved,"path":"a.sh","line":$line,"originalLine":$original,""" +
        """"first":${nodes(*listOfNotNull(first).toTypedArray())},"last":${nodes(*last)}}"""

fun history(vararg pulls: String): String = """{"data":{"search":{"nodes":[${pulls.joinToString(",")}]}}}"""

fun reviewed(
    number: Int,
    threads: List<String> = emptyList(),
    comments: List<String> = emptyList(),
    branch: String = "dispatch/abc-$number-x",
    fork: Boolean = false,
): String {
    val reviewThreads = nodes(*threads.map { """{"comments":${nodes(it)}}""" }.toTypedArray())
    return """{"number":$number,"headRefName":"$branch","isCrossRepository":$fork,""" +
        """"reviewThreads":$reviewThreads,"comments":${nodes(*comments.toTypedArray())}}"""
}

fun finding(pull: Int, category: String, severity: String = "DEFECT", at: String = REVIEWED_AT): String =
    review("**$severity** ${if (category.isEmpty()) "" else "[$category] "}It is wrong.", "r$pull")
        .replace(REVIEWED_AT, at)
