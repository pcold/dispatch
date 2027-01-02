package dev.pmcb.dispatch.session

import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.process.startDetached
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path

@Serializable
internal data class SessionJob(
    val worktree: String,
    val session: String,
    val isResumed: Boolean,
    val model: String,
    val permissionMode: String,
    val maxTurns: Long?,
    val mode: String?,
    val autoCompactWindow: Long,
) {
    fun encoded(): String = Json.encodeToString(this)
}

internal data class SessionFiles(val base: Path, val exitFile: Path) {
    val prompt: Path = Path.of("$base.prompt.md")
    val output: Path = Path.of("$base.jsonl")
    val errors: Path = Path.of("$base.stderr")
}

internal fun ProcessRunner.startSession(
    engine: Path,
    files: SessionFiles,
    job: SessionJob,
    environment: Map<String, String>,
): Long {
    val words = listOf("$engine/bin/dispatch", "--session", "${files.base}", "${files.exitFile}", job.encoded())
    return startDetached(words, environment, files.base.resolveSibling("job-wrapper.log"))
}
