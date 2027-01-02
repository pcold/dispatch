package dev.pmcb.dispatch.session

import dev.pmcb.dispatch.observed.SessionRecord
import dev.pmcb.dispatch.readOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

private val eventJson = Json { ignoreUnknownKeys = true }

internal fun SessionRecord.begunSession(): String? =
    linesOf(File(log)) { lines ->
        lines.mapNotNull(::eventIn).filter { it.subtype == "init" }.firstNotNullOfOrNull { it.session.ifEmpty { null } }
    } ?: session.takeIf {
        isResumed &&
            linesOf(File("${log.removeSuffix(".jsonl")}.stderr")) { lines ->
                lines.any { "No conversation found" in it }
            } != true
    }

internal fun SessionRecord.results(): String =
    linesOf(File(log)) { lines ->
        lines.mapNotNull(::eventIn).filter { it.type == "result" }.mapNotNull { it.result }.joinToString("\n")
    }.orEmpty()

private fun <T> linesOf(file: File, read: (Sequence<String>) -> T): T? =
    if (file.exists()) file.useLines(block = read) else null

private fun eventIn(line: String): Event? = readOrNull { eventJson.decodeFromString<Event>(line) }

@Serializable
private data class Event(
    val type: String = "",
    val subtype: String = "",
    @SerialName("session_id") val session: String = "",
    val result: String? = null,
)
