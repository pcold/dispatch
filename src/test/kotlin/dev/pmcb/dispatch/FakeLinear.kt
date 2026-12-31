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

internal class FakeLinear : HttpTransport {
    val issues = mutableMapOf<String, String>()
    var states =
        listOf(
            TeamState("todo-uuid", "Todo", 1.0, "unstarted"),
            TeamState("review-uuid", "In Review", 1002.0),
            TeamState("progress-uuid", "In Progress", 2.0),
        )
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
        disconnected?.let { throw it }
        return fixedAnswers.removeFirstOrNull() ?: HttpAnswer(200, "${jsonOf(result.toSpecification())}")
    }

    fun variablesOf(request: JsonPost): Map<String, String> =
        Json.parseToJsonElement(request.body).jsonObject.getValue("variables").jsonObject
            .mapValues { it.value.jsonPrimitive.content }

    private fun wiring(): RuntimeWiring {
        val dateTime = GraphQLScalarType.newScalar().name("DateTime").coercing(Scalars.GraphQLString.coercing).build()
        return RuntimeWiring.newRuntimeWiring().scalar(dateTime)
            .type("Query") { it.dataFetcher("issue", ::issue) }
            .type("Mutation") { it.dataFetcher("issueUpdate", ::move) }
            .type("Team") { it.dataFetcher("states", ::statesOfType) }
            .build()
    }

    private fun issue(call: DataFetchingEnvironment): Any {
        val type = issues[call.argument("id")] ?: return refusal("Entity not found: Issue")
        return mapOf("state" to mapOf("type" to type), "team" to emptyMap<String, Any>())
    }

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
