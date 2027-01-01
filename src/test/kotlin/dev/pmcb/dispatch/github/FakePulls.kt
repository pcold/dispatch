package dev.pmcb.dispatch.github

import dev.pmcb.dispatch.process.Outcome

internal const val TICKET_BRANCH = "dispatch/abc-1-fix-the-thing"
private const val PAGE_SIZE = 2

internal class FakePull(
    val number: Int,
    var state: String,
    val branch: String,
    val title: String,
    private val isFork: Boolean,
) {
    val comments = mutableListOf<Pair<String, String>>()
    val threads = mutableListOf<String>()
    var threadCount: Int? = null
    var summaries = 0

    fun listed() =
        """{"number":$number,"title":${json(title)},"state":"$state","headRefName":"$branch","baseRefName":"main",""" +
            """"headRefOid":"$HEAD","isDraft":true,"isCrossRepository":$isFork}"""

    fun content() = page("reviewThreads" to nodes(*threads.toTypedArray(), total = threadCount ?: threads.size))

    fun view() = """{"comments":[${comments.joinToString(",") { it.second }}]}"""

    fun records() = comments.filter { RECORD_HEADER in it.second }.map { it.second }
}

internal class FakePulls {
    val pulls = mutableListOf<FakePull>()
    var isLastPageMissing = false
    var outcomeOf: (List<String>) -> Outcome? = { null }
    private var lastId = 0

    fun pull(
        number: Int,
        state: String = "OPEN",
        branch: String = TICKET_BRANCH,
        title: String = "x",
        isFork: Boolean = false,
    ) = FakePull(number, state, branch, title, isFork = isFork).also { pulls += it }

    private fun idOf(pull: FakePull) = "issuecomment-${pull.number}00${++lastId}"

    fun comment(pull: FakePull, write: (String) -> String): String {
        val id = idOf(pull)
        pull.comments += id to write(id)
        return link(id)
    }

    fun summary(pull: FakePull, body: String, startsAgain: Boolean = false) {
        pull.comments.removeAll { "<!-- claude-review -->" in it.second }
        if (startsAgain) pull.summaries++
        val id = summaryId(pull.number, pull.summaries)
        pull.comments.add(0, id to review(body, id))
    }

    fun answer(words: List<String>, input: String): Outcome =
        outcomeOf(words) ?: Outcome(
            0,
            when {
                words[2] == "view" -> pullOf(words[3]).view()
                words[2] == "graphql" -> query(words)
                "PATCH" in words -> edit(words[2].substringAfterLast('/'), input)
                else -> write(pullOf(words[2].removeSuffix("/comments").substringAfterLast('/')), input)
            },
        )

    private fun pullOf(number: String) = pulls.single { it.number == number.toInt() }

    private fun query(words: List<String>): String {
        val number = words.firstOrNull { it.startsWith("pr=") }?.removePrefix("pr=")
        if (number != null) return pullOf(number).content()
        val pages = pulls.filter { it.state != "MERGED" }.chunked(PAGE_SIZE).ifEmpty { listOf(emptyList()) }
        return pages.withIndex().joinToString("") { (index, page) ->
            listPage(*page.map { it.listed() }.toTypedArray(), hasNext = isLastPageMissing || index < pages.lastIndex)
        }
    }

    private fun write(pull: FakePull, body: String): String {
        comment(pull) { own(body, it) }
        return ""
    }

    private fun edit(number: String, body: String): String {
        val id = "issuecomment-$number"
        val pull = pulls.single { pull -> pull.comments.any { it.first == id } }
        pull.comments.replaceAll { if (it.first == id) id to own(body, id) else it }
        return ""
    }
}

internal fun summaryId(pull: Int, earlier: Int = 0) = "issuecomment-${pull}99$earlier"

internal fun listPage(vararg pulls: String, hasNext: Boolean = false): String =
    """{"data":{"repository":{"pullRequests":{"pageInfo":{"hasNextPage":$hasNext,"endCursor":null},""" +
        """"nodes":[${pulls.joinToString(",")}]}}}}"""

internal fun summaryOf(head: String, number: Int, defects: Int, progress: String = " progress"): String =
    "<!-- claude-review -->\n<!-- claude-review-head: $head $EARLY W10= 0 -->\n" +
        "<!-- claude-review-history: $number $defects ab12$progress -->\n" +
        "**Verdict: ${if (defects > 0) "BLOCK" else "CLEAN"}** at `${head.take(7)}`\n\n- DEFECT: $defects\n- NIT: 0\n"
