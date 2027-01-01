package dev.pmcb.dispatch.process

import java.nio.file.Path
import kotlin.time.Duration

interface ProcessRunner {
    fun run(command: Command): Outcome
}

data class Command(
    val words: List<String>,
    val environment: Map<String, String> = emptyMap(),
    val directory: Path? = null,
    val input: String = "",
    val timeout: Duration? = null,
    val streamTo: Path? = null,
    val inheritsOutput: Boolean = false,
    val removed: Set<String> = emptySet(),
)

data class Outcome(val exitCode: Int?, val output: String = "", val errors: String = "") {
    val succeeded: Boolean get() = exitCode == 0
}
