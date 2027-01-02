package dev.pmcb.dispatch.process

import java.nio.file.Path
import kotlin.time.Duration

interface ProcessRunner {
    fun run(command: Command): Outcome
}

private val billingPrefixes = listOf("ANTHROPIC_", "CLAUDE_CODE_USE_", "CLAUDE_CODE_API_KEY")

internal fun isBillingVariable(name: String): Boolean = billingPrefixes.any { name.startsWith(it) }

data class Command(
    val words: List<String>,
    val environment: Map<String, String> = emptyMap(),
    val directory: Path? = null,
    val input: String = "",
    val inputFrom: Path? = null,
    val timeout: Duration? = null,
    val streamTo: Path? = null,
    val errorsTo: Path? = null,
    val inheritsOutput: Boolean = false,
    val removed: Set<String> = emptySet(),
)

data class Outcome(val exitCode: Int?, val output: String = "", val errors: String = "") {
    val succeeded: Boolean get() = exitCode == 0
}
