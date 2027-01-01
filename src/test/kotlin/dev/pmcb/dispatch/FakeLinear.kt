package dev.pmcb.dispatch

import dev.pmcb.dispatch.http.HttpAnswer
import dev.pmcb.dispatch.http.HttpTransport
import dev.pmcb.dispatch.http.JsonPost
import graphql.ErrorType
import graphql.ExecutionInput
import graphql.GraphQL
import graphql.Scalars
import graphql.execution.AbortExecutionException
import graphql.execution.DataFetcherResult
import graphql.schema.DataFetchingEnvironment
import graphql.schema.GraphQLScalarType
import graphql.schema.idl.RuntimeWiring
import graphql.schema.idl.SchemaGenerator
import graphql.schema.idl.SchemaParser
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException

private val refusals = setOf(ErrorType.InvalidSyntax, ErrorType.ValidationError)

internal data class TeamState(val id: String, val name: String, val position: Double, val type: String = "started")

internal data class BoardIssue(
    val identifier: String,
    val title: String = "Title of $identifier",
    val description: String? = "Text of $identifier",
    val priority: Double = 3.0,
    val createdAt: String = "2026-01-01T00:00:00.000Z",
    val state: String = "Todo",
    val label: String = "ready",
    val relations: List<Relation>? = emptyList(),
    val hasMoreRelations: Boolean = false,
)

internal data class Relation(val issue: String, val state: String, val type: String = "blocks")

internal data class LinearComment(val issue: String, val body: String, val isMine: Boolean?)

internal class FakeLinear : HttpTransport {
    val issues = mutableMapOf<String, String>()
    val board = mutableListOf<BoardIssue>()
    var pageSize = 100
    var hasCursors = true
    var beforeAnswer: (JsonPost) -> Unit = {}
    var states =
        listOf(
            TeamState("todo-uuid", "Todo", 1.0, "unstarted"),
            TeamState("review-uuid", "In Review", 1002.0),
            TeamState("progress-uuid", "In Progress", 2.0),
        )
    val comments = mutableListOf<LinearComment>()
    var moveError: String? = null
    var disconnected: IOException? = null
    val fixedAnswers = ArrayDeque<HttpAnswer>()
    val posts = mutableListOf<JsonPost>()
    val moves = mutableListOf<Pair<String, String>>()

    private val server: GraphQL =
        SchemaParser().parse(File("tests/linear.graphql"))
            .let { GraphQL.newGraphQL(SchemaGenerator().makeExecutableSchema(it, wiring())).build() }

    override fun post(request: JsonPost): HttpAnswer {
        posts += request
        val query = Json.parseToJsonElement(request.body).jsonObject.getValue("query").jsonPrimitive.content
        val input = ExecutionInput.newExecutionInput(query).variables(variablesOf(request)).build()
        val result = server.execute(input)
        val refused = result.errors.filter { it.errorType in refusals }
        check(refused.isEmpty()) { "The schema of Linear does not allow ${request.body}: $refused" }
        beforeAnswer(request)
        disconnected?.let { throw it }
        return fixedAnswers.removeFirstOrNull() ?: HttpAnswer(200, "${jsonOf(result.toSpecification())}")
    }

    fun variablesOf(request: JsonPost): Map<String, String> =
        Json.parseToJsonElement(request.body).jsonObject.getValue("variables").jsonObject
            .mapValues { it.value.jsonPrimitive.content }

    private fun wiring(): RuntimeWiring {
        val dateTime = GraphQLScalarType.newScalar().name("DateTime").coercing(Scalars.GraphQLString.coercing).build()
        return RuntimeWiring.newRuntimeWiring().scalar(dateTime)
            .type("Query") { it.dataFetcher("issue", ::issue).dataFetcher("issues", ::issuesOf) }
            .type("Issue") { it.dataFetcher("comments", ::commentsOf) }
            .type("Mutation") { it.dataFetcher("issueUpdate", ::move).dataFetcher("commentCreate", ::comment) }
            .type("Team") { it.dataFetcher("states", ::statesOfType) }
            .build()
    }

    private fun issue(call: DataFetchingEnvironment): Any {
        val asked = board.find { it.identifier == call.argument("id") }
        if (asked != null) return relationsOf(asked)
        val type = issues[call.argument("id")] ?: return refusal("Entity not found: Issue")
        val id = call.argument("id")
        return mapOf("identifier" to id, "state" to mapOf("type" to type), "team" to emptyMap<String, Any>())
    }

    private fun commentsOf(call: DataFetchingEnvironment): Any {
        val issue = call.getSource<Map<String, Any>>()?.get("identifier")
        val newestFirst = comments.filter { it.issue == issue }.asReversed()
        val start = call.getArgument<String>("after")?.toInt() ?: 0
        val end = start + (call.getArgument<Int>("first") ?: 50)
        val nodes =
            newestFirst.drop(start).take(end - start).map { comment ->
                mapOf(
                    "body" to comment.body,
                    "url" to "https://linear.app/x/issue/$issue#comment-1",
                    "user" to comment.isMine?.let { mapOf("isMe" to it) },
                )
            }
        val page = mapOf("hasNextPage" to (end < newestFirst.size), "endCursor" to "$end")
        return mapOf("nodes" to nodes, "pageInfo" to page)
    }

    private fun comment(call: DataFetchingEnvironment): Any {
        val issue = call.argument("input", "issueId")
        if (issue !in issues) return refusal("Entity not found: Issue")
        comments += LinearComment(issue, call.argument("input", "body"), isMine = true)
        return mapOf("success" to true)
    }

    private fun relationsOf(issue: BoardIssue): Any {
        val relations = issue.relations ?: return refusal("No relations")
        val nodes =
            relations.map {
                mapOf("type" to it.type, "issue" to issueOf(it.issue, it.state))
            }
        val page = mapOf("nodes" to nodes, "pageInfo" to mapOf("hasNextPage" to issue.hasMoreRelations))
        return mapOf("inverseRelations" to page)
    }

    private fun issuesOf(call: DataFetchingEnvironment): Any {
        val state = call.argument("filter", "state", "name", "eq")
        val label = call.argument("filter", "labels", "some", "name", "eq")
        val start = (call.arguments["after"] as String?)?.toInt() ?: 0
        val ready = if (call.argument("filter", "team", "key", "eq") == "ABC") board else emptyList()
        val rest = ready.filter { it.state == state && it.label == label }.drop(start)
        val end = "${start + pageSize}".takeIf { hasCursors }
        return mapOf(
            "nodes" to rest.take(pageSize).map(::fieldsOf),
            "pageInfo" to mapOf("hasNextPage" to (rest.size > pageSize), "endCursor" to end),
        )
    }

    private fun issueOf(identifier: String, state: String): Map<String, Any> =
        mapOf("identifier" to identifier, "state" to mapOf("type" to state))

    private fun fieldsOf(issue: BoardIssue): Map<String, Any?> =
        mapOf(
            "identifier" to issue.identifier,
            "title" to issue.title,
            "description" to issue.description,
            "priority" to issue.priority,
            "createdAt" to issue.createdAt,
        )

    private fun statesOfType(call: DataFetchingEnvironment): Any {
        val type = call.argument("filter", "type", "eq")
        return mapOf("nodes" to states.filter { it.type == type })
    }

    private fun move(call: DataFetchingEnvironment): Any {
        moveError?.let { return refusal(it) }
        moves += call.argument("id") to call.argument("input", "stateId")
        return mapOf("success" to true)
    }

    private fun refusal(message: String): Any =
        DataFetcherResult.newResult<Any>().error(AbortExecutionException(message)).build()
}

private fun DataFetchingEnvironment.argument(vararg path: String): String =
    path.fold<String, Any?>(arguments) { value, name -> (value as Map<*, *>)[name] } as String

private fun jsonOf(value: Any?): JsonElement =
    when (value) {
        null -> JsonNull
        is Map<*, *> -> JsonObject(value.entries.associate { "${it.key}" to jsonOf(it.value) })
        is List<*> -> JsonArray(value.map(::jsonOf))
        is Number -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value = value)
        else -> JsonPrimitive("$value")
    }
