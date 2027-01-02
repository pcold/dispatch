package dev.pmcb.dispatch.queue

import dev.pmcb.dispatch.Linear
import dev.pmcb.dispatch.LinearAnswer
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.State
import dev.pmcb.dispatch.StateType
import dev.pmcb.dispatch.observed.withoutParentheses
import dev.pmcb.dispatch.orElse
import kotlinx.serialization.Serializable
import kotlinx.serialization.serializer
import kotlin.time.Instant

private const val READY =
    "query(\$team: String!, \$state: String!, \$label: String!, \$after: String) { " +
        "issues(first: 100, after: \$after, filter: {team: {key: {eq: \$team}}, state: {name: {eq: \$state}}, " +
        "labels: {some: {name: {eq: \$label}}}}) { " +
        "nodes { identifier title description priority createdAt } pageInfo { hasNextPage endCursor } } }"
private const val RELATIONS =
    "query(\$id: String!) { issue(id: \$id) { inverseRelations(first: 250) { " +
        "nodes { type issue { identifier state { type } } } pageInfo { hasNextPage } } } }"
private const val AFTER_EVERY_PRIORITY = 5.0
private val ownerLine = Regex("(?isU)[-+*_>#\\s]*owner[*_\\s]*:(.*)")
private val asciiCapitals = Regex("[A-Z]+")

@Serializable
internal data class ReadyIssue(
    val identifier: String,
    val title: String,
    val description: String?,
    val priority: Double,
    val createdAt: Instant,
) {
    val owner: String?
        get() {
            val line = description?.splitToSequence('\n')?.firstNotNullOfOrNull(ownerLine::matchEntire)
            return line?.let { plainName(it.groupValues.last()) }
        }
}

internal fun Linear.readyIssues(settings: Settings): LinearAnswer<List<ReadyIssue>> {
    val label = settings[Setting.PULL_LABEL] ?: return LinearAnswer.Received(emptyList())
    val filter =
        mapOf("team" to settings[Setting.LINEAR_TEAM], "state" to settings[Setting.PULL_STATE], "label" to label)
    val owner = settings[Setting.PULL_OWNER]?.let(::plainName)
    val issues = pagesFrom(filter, emptyList()).orElse { return LinearAnswer.Missing(it) }
    return LinearAnswer.Received(
        issues.filter { owner == null || it.owner == owner }
            .distinctBy { it.identifier }
            .sortedWith(compareBy({ if (it.priority == 0.0) AFTER_EVERY_PRIORITY else it.priority }, { it.createdAt })),
    )
}

private tailrec fun Linear.pagesFrom(
    variables: Map<String, String>,
    earlier: List<ReadyIssue>,
): LinearAnswer<List<ReadyIssue>> {
    val answer = ask(serializer<ReadyData>(), READY, variables)
    val (nodes, page) = answer.orElse { return LinearAnswer.Missing(it) }.issues
    if (!page.hasNextPage) return LinearAnswer.Received(earlier + nodes)
    val cursor = page.endCursor ?: return LinearAnswer.Missing(null)
    return pagesFrom(variables + ("after" to cursor), earlier + nodes)
}

internal fun Linear.blockersOf(ticket: String): LinearAnswer<List<String>> {
    val answer = ask(serializer<RelationsData>(), RELATIONS, mapOf("id" to ticket))
    val relations = answer.orElse { return LinearAnswer.Missing(it) }.issue.inverseRelations
    val blockers = relations.nodes.filter { it.type == "blocks" && it.issue.state.stateType != StateType.COMPLETED }
    val unread = listOf("more relations than the engine reads").filter { relations.pageInfo.hasNextPage }
    return LinearAnswer.Received(blockers.map { it.issue.identifier } + unread)
}

private fun plainName(text: String): String {
    val name = withoutParentheses(text, "").trim { it.isWhitespace() || it in "*_" }
    return asciiCapitals.replace(name) { it.value.lowercase() }
}

@Serializable
internal data class PageInfo(val hasNextPage: Boolean, val endCursor: String? = null)

@Serializable
private data class ReadyData(val issues: Page) {
    @Serializable
    data class Page(val nodes: List<ReadyIssue>, val pageInfo: PageInfo)
}

@Serializable
private data class RelationsData(val issue: Issue) {
    @Serializable
    data class Issue(val inverseRelations: Relations)

    @Serializable
    data class Relations(val nodes: List<Relation>, val pageInfo: PageInfo)

    @Serializable
    data class Relation(val type: String, val issue: Blocker)

    @Serializable
    data class Blocker(val identifier: String, val state: State)
}
