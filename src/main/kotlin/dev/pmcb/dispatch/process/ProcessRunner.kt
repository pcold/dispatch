package dev.pmcb.dispatch.process

import java.nio.file.Path
import kotlin.time.Duration

interface ProcessRunner {
    fun run(command: Command): Outcome
}

internal val billingVariables =
    setOf(
        "ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_BASE_URL",
        "CLAUDE_CODE_USE_BEDROCK", "CLAUDE_CODE_USE_VERTEX", "CLAUDE_CODE_USE_FOUNDRY",
    )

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
