package dev.pmcb.dispatch.queue

import dev.pmcb.dispatch.Linear
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.State
import dev.pmcb.dispatch.StateType
import dev.pmcb.dispatch.controlCharacter
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.Category
import dev.pmcb.dispatch.github.CategoryTag
import dev.pmcb.dispatch.github.GitHubReader
import dev.pmcb.dispatch.github.NIT
import dev.pmcb.dispatch.github.NitCategory
import dev.pmcb.dispatch.github.PastFinding
import dev.pmcb.dispatch.github.UnknownCategory
import dev.pmcb.dispatch.observed.isTicket
import dev.pmcb.dispatch.orElse
import dev.pmcb.dispatch.replaceText
import dev.pmcb.dispatch.suffix
import kotlinx.serialization.Serializable
import kotlinx.serialization.serializer
import java.io.IOException
import java.util.UUID
import kotlin.time.Instant

private const val ISSUE_FIELDS = "identifier title description completedAt archivedAt state { type }"
private const val FIND =
    "query(\$team: String!, \$marker: String!) { teams(filter: {key: {eq: \$team}}) { nodes { id } } " +
        "issues(first: 250, filter: {description: {contains: \$marker}}, includeArchived: true) { " +
        "nodes { $ISSUE_FIELDS } pageInfo { hasNextPage } } }"
private const val CREATE =
    "mutation(\$id: String!, \$team: String!, \$title: String!, \$description: String!) { " +
        "issueCreate(input: {id: \$id, teamId: \$team, priority: 1, title: \$title, description: \$description}) { " +
        "issue { $ISSUE_FIELDS } } }"
private const val LINKED_FINDINGS = 20
private const val UUID_VERSION_INDEX = 14
private val ruleCategories = (Category.entries - NitCategory.OTHER).sortedBy { it.tag }

internal class RuleTickets(
    private val linear: Linear,
    private val gitHub: GitHubReader,
    private val settings: Settings,
    private val log: (String) -> Unit,
) {
    private val tickets = settings[Setting.DISPATCH_HOME].resolve("tickets")
    private val team = settings[Setting.LINEAR_TEAM]
    private val marker = "dispatch-rule:${settings[Setting.GH_REPO]}:"

    fun fileAndListWaiting(): List<String> {
        if (settings[Setting.LINEAR_API_KEY] == null) return emptyList()
        val answer = linear.ask(serializer<RuleData>(), FIND, mapOf("team" to team, "marker" to marker))
        val (teams, issues) = answer.orElse { return logNotAsked(it) }
        val teamId = teams.nodes.firstOrNull()?.id ?: return logNotAsked("it has no team $team")
        if (issues.pageInfo.hasNextPage) return logNotAsked("more issues than the engine reads")
        val history = pastFindings()
        logUnknown(history, issues.nodes)
        return ruleCategories.flatMap { category ->
            val earlier = issues.nodes.filter { category in it.categories(marker) }
            val found = history.filter { it.category == category }
            val waiting =
                earlier.filter { it.isWaiting }.ifEmpty { listOfNotNull(create(category, found, earlier, teamId)) }
            waiting.filter { isTicket(it.identifier, team) && hasFile(it, category) }.map { it.identifier }
        }.distinct()
    }

    private fun pastFindings(): List<PastFinding> =
        when (val history = gitHub.reviewHistory()) {
            is Answer.Known -> history.value.sortedBy { it.createdAt }
            is Answer.Missing -> {
                logLine("rules: could not read the review findings from GitHub: ${history.reason}")
                emptyList()
            }
        }

    private fun logUnknown(history: List<PastFinding>, issues: List<RuleIssue>) {
        history.groupBy { it.category }.forEach { (category, found) ->
            if (category !is UnknownCategory) return@forEach
            val count = "findings that count for no rule: ${found.size}, the latest: ${found.last().url}"
            logLine("rules: cannot parse the category \"${category.tag}\", $count")
        }
        issues.forEach { issue ->
            issue.categories(marker).filterIsInstance<UnknownCategory>().forEach {
                logLine("rules: cannot parse the category \"${it.tag}\" in the marker line of ${issue.identifier}")
            }
        }
    }

    private fun recurs(findings: List<PastFinding>): Boolean {
        val (nits, others) = findings.partition { it.severity == NIT }
        return recurs(nits, settings[Setting.RULE_AFTER_NITS]) || recurs(others, settings[Setting.RULE_AFTER_DEFECTS])
    }

    private fun recurs(findings: List<PastFinding>, limit: Long): Boolean =
        limit > 0 && findings.distinctBy { it.pull }.size >= limit

    private fun create(
        category: Category,
        found: List<PastFinding>,
        known: List<RuleIssue>,
        teamId: String,
    ): RuleIssue? {
        if (known.any { it.state.stateType != StateType.COMPLETED }) return null
        val start = known.maxOfOrNull { it.completedAt ?: Instant.DISTANT_FUTURE } ?: Instant.DISTANT_PAST
        val findings = found.filter { it.createdAt > start }
        if (!recurs(findings)) return null
        val input =
            mapOf(
                "id" to sameIdInVersion4Form("$marker${category.tag} $start"),
                "team" to teamId,
                "title" to "Make the build fail on recurring review findings: ${category.tag}",
                "description" to descriptionOf(category, findings),
            )
        val answer = linear.ask(serializer<CreateData>(), CREATE, input)
        return answer.orElse { return logNotFiled(category, it) }.issueCreate.issue
    }

    private fun descriptionOf(category: Category, findings: List<PastFinding>): String {
        val pulls = "https://github.com/${settings[Setting.GH_REPO]}/pull"
        val links =
            findings.takeLast(LINKED_FINDINGS).joinToString("\n") {
                "- ${it.severity} in [PR #${it.pull}]($pulls/${it.pull}): ${it.url}"
            }
        return """
            |The AI review keeps finding problems of the category "${category.tag}" in different pull requests. Add a lint,
            |formatter, test or harness rule that makes the build fail on this class of problem, so that it cannot come back.
            |
            |The latest findings:
            |
            |$links
            |
            |The engine finds this ticket by the next line, so do not change it.
            |
            |`$marker${category.tag}`
            """.trimMargin()
    }

    @Suppress("CaughtExceptionLogging") // -- this logs it in dispatch.log
    private fun hasFile(issue: RuleIssue, category: Category): Boolean {
        val file = tickets.resolve("${issue.identifier}.md")
        if (file.toFile().hasText) return true
        return try {
            file.replaceText("${issue.title.replace(controlCharacter, " ")}\n\n${issue.description.orEmpty()}\n")
            logLine("${issue.identifier}: queued, because its rule issue for the category ${category.tag} waits")
            true
        } catch (failed: IOException) {
            logLine("rules: could not write the file of ${issue.identifier}: $failed")
            false
        }
    }

    private fun logNotAsked(reason: String?): List<String> {
        logLine("rules: could not ask Linear about the rule tickets${suffix(reason)}")
        return emptyList()
    }

    private fun logNotFiled(category: Category, reason: String?): RuleIssue? {
        logLine("rules: could not file a ticket for the category ${category.tag}${suffix(reason)}")
        return null
    }

    private fun logLine(message: String) = log(message.replace(controlCharacter, " "))
}

private fun sameIdInVersion4Form(name: String): String =
    "${UUID.nameUUIDFromBytes(name.toByteArray())}".replaceRange(UUID_VERSION_INDEX, UUID_VERSION_INDEX + 1, "4")

@Serializable
private data class RuleData(val teams: Teams, val issues: Issues) {
    @Serializable
    data class Teams(val nodes: List<Team>)

    @Serializable
    data class Team(val id: String)

    @Serializable
    data class Issues(val nodes: List<RuleIssue>, val pageInfo: PageInfo)
}

@Serializable
private data class CreateData(val issueCreate: Result) {
    @Serializable
    data class Result(val issue: RuleIssue)
}

@Serializable
private data class RuleIssue(
    val identifier: String,
    val title: String,
    val description: String?,
    val completedAt: Instant?,
    val archivedAt: Instant?,
    val state: State,
) {
    val isWaiting: Boolean get() = archivedAt == null && state.stateType.isBeforeStart

    fun categories(marker: String): Set<CategoryTag> {
        val lines = description.orEmpty().lines().map { it.trimEnd() }
        return lines.filter { it.startsWith("`$marker") && it.indexOf('`', startIndex = 1) == it.lastIndex }
            .map { Category.parse(it.removeSurrounding("`").removePrefix(marker)) }
            .toSet()
    }
}
