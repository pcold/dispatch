package dev.pmcb.dispatch.process

import java.io.IOException
import java.lang.ProcessBuilder.Redirect
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private val secrets = setOf("LINEAR_API_KEY", "DISPATCH_WEBHOOK_URL", "DISPATCH_WEBHOOK_SECRET")

class SystemProcessRunner(environment: Map<String, String>) : ProcessRunner {
    private val inherited = environment - secrets + ("GIT_TERMINAL_PROMPT" to "0")

    @OptIn(ExperimentalPathApi::class)
    override fun run(command: Command): Outcome {
        val files = createTempDirectory("dispatch")
        return try {
            run(command, files)
        } finally {
            files.deleteRecursively()
        }
    }

    @Suppress("CaughtExceptionLogging") // -- the caller gets the exit code that a shell gives for a missing program
    private fun run(command: Command, files: Path): Outcome {
        val input = command.inputFrom ?: files.resolve("input").apply { writeText(command.input) }
        val output = command.streamTo ?: files.resolve("output")
        val errors = command.errorsTo ?: files.resolve("errors")
        val builder = ProcessBuilder(command.words).directory(command.directory?.toFile())
        builder.redirectInput(input.toFile()).redirectOutput(output.toFile()).redirectError(errors.toFile())
        if (command.inheritsOutput) builder.redirectOutput(Redirect.INHERIT).redirectError(Redirect.INHERIT)
        builder.environment().apply { clear() }.putAll(inherited - command.removed + command.environment)
        val process =
            try {
                builder.start()
            } catch (error: IOException) {
                command.errorsTo?.writeText("${error.message}\n")
                return Outcome(127, errors = "${error.message}\n")
            }
        val exitCode = exitCodeOf(process, command)
        return Outcome(exitCode, textOf(output, command.streamTo), textOf(errors, command.errorsTo))
    }

    private fun textOf(file: Path, ofCaller: Path?): String =
        if (ofCaller == null && file.exists()) file.readText() else ""

    private fun exitCodeOf(process: Process, command: Command): Int? {
        val limit = command.timeout ?: return process.waitFor()
        if (process.waitFor(limit.inWholeMilliseconds, TimeUnit.MILLISECONDS)) return process.exitValue()
        val descendants = process.descendants().toList()
        process.destroyForcibly().waitFor()
        descendants.forEach { it.destroyForcibly() }
        return null
    }
}
