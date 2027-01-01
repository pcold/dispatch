package dev.pmcb.dispatch.git

import dev.pmcb.dispatch.github.Answer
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

    fun addedLines(base: String, head: String): Answer<String> =
        ifGitFails({ Answer.Missing(it) }) {
            val diff = read("diff", "--no-ext-diff", "--no-textconv", "--no-color", "-a", "-M", "-l0", "$base...$head")
            val files = "\n$diff".replace("\u0000", "").split("\ndiff ")
            val hunks = files.flatMap { file -> file.split('\n').dropWhile { !it.startsWith("@@") } }
            Answer.Known(hunks.filter { it.startsWith('+') }.joinToString("\n") { it.drop(1) })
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
