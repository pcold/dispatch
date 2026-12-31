package dev.pmcb.dispatch

import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.process.secrets
import java.io.IOException
import java.io.PrintStream
import java.nio.file.InvalidPathException
import java.time.Clock
import kotlin.io.path.createDirectories

private const val USAGE = "usage: dispatch.sh <machine file> install|run|once|status|cleanup|hold|release <ticket>"
private val folders = listOf("tickets", "state", "logs", "events", "rules")

private class Refusal(message: String, cause: Throwable? = null) : Exception(message, cause)

internal val commands = setOf("install", "run", "once", "status", "cleanup", "hold", "release")

internal fun refuse(message: String): Nothing = throw Refusal(message)

class Cli(runner: ProcessRunner, clock: Clock, environment: Map<String, String>, private val errors: PrintStream) {
    private val loader = ConfigLoader(runner, clock, environment.filterKeys { it in secrets + "HOME" }, errors)

    @Suppress("CaughtExceptionLogging") // -- this prints the message for the user, as die does in dispatch.sh
    fun run(arguments: List<String>): Int {
        val message =
            try {
                execute(arguments)
                return 0
            } catch (refusal: Refusal) {
                refusal.message
            } catch (error: InvalidPathException) {
                "could not read the config: ${error.reason}"
            } catch (error: IOException) {
                "could not read the config: $error"
            }
        errors.println("dispatch: $message")
        return 1
    }

    private fun execute(arguments: List<String>) {
        if (arguments.size < 2) refuse(USAGE)
        val (machineFile, command) = arguments
        val config = loader.load(machineFile, command)
        when (command) {
            "install" -> install(config)
            in commands -> refuse("not ported yet: $command")
            else -> refuse(USAGE)
        }
    }

    private fun install(config: Config) {
        val queue = config.home.resolve("queue.txt")
        val all = folders.map(config.home::resolve) + listOfNotNull(config.worktrees, config.slots?.folder)
        orRefuse("could not create the state directories") { all.forEach { it.createDirectories() } }
        orRefuse("could not create $queue") { queue.toFile().appendText("") }
    }

    private fun orRefuse(message: String, action: () -> Unit) =
        try {
            action()
        } catch (error: IOException) {
            errors.println("$error")
            throw Refusal(message, error)
        }
}
