package dev.pmcb.dispatch

import dev.pmcb.dispatch.http.HttpAnswer
import dev.pmcb.dispatch.http.HttpTransport
import dev.pmcb.dispatch.http.JsonPost
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.serializer
import java.io.IOException
import java.net.URI
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

private const val STATE = "query(\$id: String!) { issue(id: \$id) { state { type } } }"
private const val STATE_AND_TEAM =
    "query(\$id: String!) { issue(id: \$id) { state { type } " +
        "team { states(filter: {type: {eq: \"started\"}}) { nodes { id name position } } } } }"
private const val MOVE =
    "mutation(\$id: String!, \$state: String!) { issueUpdate(id: \$id, input: {stateId: \$state}) { success } }"
private val endpoint = URI("https://api.linear.app/graphql")
private val timeLimit = 10.seconds
internal val controlCharacter = Regex("\\p{Cc}")
private val json = Json { ignoreUnknownKeys = true }

internal enum class StateType(val isBeforeStart: Boolean = false) {
    TRIAGE(isBeforeStart = true),
    BACKLOG(isBeforeStart = true),
    UNSTARTED(isBeforeStart = true),
    STARTED,
    COMPLETED,
    CANCELED,
    DUPLICATE,
    OTHER,
}

internal sealed interface LinearAnswer<out T> {
    data class Received<out T>(val value: T) : LinearAnswer<T>

    data class Missing(val reason: String?) : LinearAnswer<Nothing>
}

internal inline fun <T> LinearAnswer<T>.orElse(onMissing: (String?) -> T): T =
    when (this) {
        is LinearAnswer.Received -> value
        is LinearAnswer.Missing -> onMissing(reason)
    }

internal class Linear(
    private val transport: HttpTransport,
    private val key: Secret?,
    private val log: (String) -> Unit,
) {
    fun stateOf(ticket: String): LinearAnswer<StateType> =
        when (val answer = ask(serializer<StateData>(), STATE, mapOf("id" to ticket))) {
            is LinearAnswer.Received -> LinearAnswer.Received(answer.value.issue.state.stateType)
            is LinearAnswer.Missing -> answer
        }

    fun moveToInProgress(ticket: String) {
        if (key == null) return
        val issue =
            when (val answer = ask(serializer<TeamData>(), STATE_AND_TEAM, mapOf("id" to ticket))) {
                is LinearAnswer.Received -> answer.value.issue
                is LinearAnswer.Missing -> return logNotMoved(ticket, answer.reason)
            }
        if (!issue.state.stateType.isBeforeStart) return
        val target =
            issue.team.states.nodes.minByOrNull { it.position }
                ?: return logNotMoved(ticket, "its team has no started state")
        when (val answer = ask(serializer<MoveData>(), MOVE, mapOf("id" to ticket, "state" to target.id))) {
            is LinearAnswer.Received ->
                if (answer.value.issueUpdate.success) {
                    logLine("$ticket: moved to ${target.name} in Linear")
                } else {
                    logNotMoved(ticket, reason = null)
                }
            is LinearAnswer.Missing -> logNotMoved(ticket, answer.reason)
        }
    }

    fun <T> ask(
        type: DeserializationStrategy<T>,
        query: String,
        variables: Map<String, String>,
    ): LinearAnswer<T> {
        val authorization = key ?: return LinearAnswer.Missing(null)
        val request =
            mapOf(
                "query" to JsonPrimitive(query),
                "variables" to JsonObject(variables.mapValues { JsonPrimitive(it.value) }),
            )
        val post = JsonPost(endpoint, authorization, "${JsonObject(request)}", timeLimit)
        val answer = send(post) ?: return LinearAnswer.Missing(null)
        val body = readOrNull { json.parseToJsonElement(answer.body) as? JsonObject }
        val errors = readOrNull { json.decodeFromJsonElement(serializer<Errors>(), body ?: JsonNull) }?.errors.orEmpty()
        val reason = errors.firstOrNull()?.message?.ifEmpty { null }
        if (answer.status !in 200..299) {
            logLine("Linear refused a request with HTTP ${answer.status}${suffix(reason)}")
            return LinearAnswer.Missing(null)
        }
        val data = readOrNull { json.decodeFromJsonElement(type, body?.get("data") ?: JsonNull) }
        return if (data == null) LinearAnswer.Missing(reason) else LinearAnswer.Received(data)
    }

    @Suppress("CaughtExceptionLogging") // -- this logs it in dispatch.log
    private fun send(post: JsonPost): HttpAnswer? =
        try {
            transport.post(post)
        } catch (error: IOException) {
            logLine("could not ask Linear: ${error.message}")
            null
        }

    private fun logNotMoved(ticket: String, reason: String?) =
        logLine("$ticket: could not move it to In Progress in Linear${suffix(reason)}")

    private fun logLine(message: String) = log(message.replace(controlCharacter, " "))
}

internal fun newUuid(): String = "${UUID.randomUUID()}"

internal fun suffix(reason: String?) = if (reason == null) "" else ": $reason"

@Suppress("CaughtExceptionLogging") // -- text that is not the expected JSON is no answer
private fun <T> readOrNull(read: () -> T): T? =
    try {
        read()
    } catch (_: IllegalArgumentException) {
        null
    }

@Serializable
private data class Errors(val errors: List<Error>) {
    @Serializable
    data class Error(val message: String)
}

@Serializable
internal data class State(val type: String) {
    val stateType: StateType get() = StateType.entries.find { it.name.lowercase() == type } ?: StateType.OTHER
}

@Serializable
private data class StateData(val issue: Issue) {
    @Serializable
    data class Issue(val state: State)
}

@Serializable
private data class TeamData(val issue: Issue) {
    @Serializable
    data class Issue(val state: State, val team: Team)

    @Serializable
    data class Team(val states: States)

    @Serializable
    data class States(val nodes: List<StartedState>)

    @Serializable
    data class StartedState(val id: String, val name: String, val position: Double)
}

@Serializable
private data class MoveData(val issueUpdate: Result) {
    @Serializable
    data class Result(val success: Boolean)
}
