package dev.pmcb.dispatch.git

import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.process.ProcessRunner
import java.nio.file.Path

internal class GitFailure(override val message: String) : Exception(message)

internal class Git(private val runner: ProcessRunner, private val directory: Path) {
    fun attempt(vararg arguments: String): Outcome =
        runner.run(Command(listOf("git", "-C", "$directory") + arguments))

    fun read(vararg arguments: String): String = attempt(*arguments).orThrow(arguments.joinToString(" ")).output

    fun fetch() {
        read("fetch", "-q", "--prune", "origin")
    }
}

internal fun Outcome.orThrow(command: String): Outcome =
    if (succeeded) this else throw GitFailure("git $command failed: ${errors.trim()}")

@Suppress("CaughtExceptionLogging") // -- the caller gets the message in a typed result
internal inline fun <T> ifGitFails(resultOf: (message: String) -> T, action: () -> T): T =
    try {
        action()
    } catch (failure: GitFailure) {
        resultOf(failure.message)
    }
