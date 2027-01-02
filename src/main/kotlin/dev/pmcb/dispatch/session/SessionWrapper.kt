package dev.pmcb.dispatch.session

import dev.pmcb.dispatch.Refusal
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.process.isBillingVariable
import dev.pmcb.dispatch.push.isPushGuard
import dev.pmcb.dispatch.refuse
import dev.pmcb.dispatch.replaceText
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val NO_WORKTREE = 97
private const val NOT_STARTED = 98
private const val LONG_COMMAND_MS = 1_800_000
private const val INACTIVE = "the push guard is not active. See dispatch.log, and check that git is 2.31 or later."
private val specialInPattern = Regex("""[\[\]*?\\]""")

internal class SessionWrapper(
    private val runner: ProcessRunner,
    private val variables: Map<String, String>,
    private val files: SessionFiles,
) {
    @Suppress("CaughtExceptionLogging") // -- the reason goes to the log of the session, where the engine reads it
    fun run(argument: String): Int {
        val exitCode =
            try {
                runSession(argument)
            } catch (refusal: Refusal) {
                return notStarted("${refusal.message}")
            } catch (error: IOException) {
                return notStarted("of an error: $error")
            }
        return finish(exitCode)
    }

    private fun finish(exitCode: Int): Int {
        files.exitFile.replaceText("$exitCode\n")
        return exitCode
    }

    private fun notStarted(reason: String): Int {
        try {
            files.errors.writeText("dispatch: session not started, because $reason\n")
        } finally {
            finish(NOT_STARTED)
        }
        return NOT_STARTED
    }

    private fun runSession(argument: String): Int {
        val job = decode(argument)
        val worktree = Path.of(job.worktree)
        if (!worktree.isDirectory()) return NO_WORKTREE
        val environment = ofJob() + guardedGit(worktree)
        val prompt = files.prompt.readText()
        if (job.mode != null) files.prompt.replaceText("${job.mode}\n$prompt")
        val command =
            Command(
                wordsOf(job),
                environment,
                worktree,
                inputFrom = files.prompt,
                streamTo = files.output,
                errorsTo = files.errors,
                removed = variables.keys.filter(::isBillingVariable).toSet(),
            )
        return checkNotNull(runner.run(command).exitCode) { "a session has no time limit" }
    }

    private fun decode(argument: String): SessionJob =
        try {
            Json.decodeFromString(argument)
        } catch (error: SerializationException) {
            throw Refusal("the engine was updated while it ran. Restart the dispatcher.", error)
        }

    private fun ofJob(): Map<String, String> =
        buildMap {
            put("CLAUDE_CODE_PRINT_BG_WAIT_CEILING_MS", "0")
            put("DISPATCH_JOB_PID", "${ProcessHandle.current().pid()}")
            if (!variables["DISPATCH_LOCAL_REVIEW"].isNullOrEmpty()) put("BASH_MAX_TIMEOUT_MS", "$LONG_COMMAND_MS")
        }

    private fun guardedGit(worktree: Path): Map<String, String> {
        val guard = Path.of(variables["DISPATCH_PUSH_GUARD"].orEmpty().ifEmpty { refuse(INACTIVE) })
        val present = countIn("GIT_CONFIG_COUNT") ?: 0
        val count = minOf(present, countIn("DISPATCH_GIT_CONFIG_COUNT") ?: present)
        val repository = revParse(worktree, emptyMap(), "--path-format=absolute", "--git-common-dir")
        val pattern = repository.replace(specialInPattern) { "\\${it.value}" }
        val environment =
            mapOf(
                "DISPATCH_GIT_CONFIG_COUNT" to "$count",
                "GIT_CONFIG_COUNT" to "${count + 2}",
                "GIT_CONFIG_KEY_$count" to "includeIf.gitdir:$pattern.path",
                "GIT_CONFIG_VALUE_$count" to "$guard/gitconfig",
                "GIT_CONFIG_KEY_${count + 1}" to "includeIf.gitdir:$pattern/worktrees/*.path",
                "GIT_CONFIG_VALUE_${count + 1}" to "$guard/gitconfig",
            )
        val hooks = guard.resolve("hooks")
        val isActive = Path.of(revParse(worktree, environment, "--git-path", "hooks")) == hooks
        if (!isActive || !isPushGuard(hooks.resolve("pre-push"))) refuse(INACTIVE)
        return environment
    }

    private fun countIn(name: String): Int? {
        val text = variables[name].orEmpty().ifEmpty { return null }
        return text.toIntOrNull()?.takeIf { it >= 0 } ?: refuse("$name is not a number of git settings.")
    }

    private fun revParse(worktree: Path, environment: Map<String, String>, vararg arguments: String): String {
        val outcome = runner.run(Command(listOf("git", "rev-parse") + arguments, environment, worktree))
        if (!outcome.succeeded) refuse("$INACTIVE ${outcome.errors.trim()}")
        return outcome.output.removeSuffix("\n")
    }

    private fun wordsOf(job: SessionJob): List<String> =
        listOf("claude", "-p", if (job.isResumed) "--resume" else "--session-id", job.session) +
            listOf("--model", job.model, "--permission-mode", job.permissionMode) +
            listOf("--settings", settingsOf(job), "--output-format", "stream-json", "--verbose") +
            job.maxTurns?.let { listOf("--max-turns", "$it") }.orEmpty()

    private fun settingsOf(job: SessionJob): String =
        buildJsonObject {
            put("autoCompactEnabled", JsonPrimitive(value = true))
            putJsonObject("env") {
                put("CLAUDE_CODE_AUTO_COMPACT_WINDOW", "${job.autoCompactWindow}")
                put("CLAUDE_AUTOCOMPACT_PCT_OVERRIDE", "")
                put("DISABLE_AUTO_COMPACT", "")
            }
        }.toString()
}
