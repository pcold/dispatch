package dev.pmcb.dispatch

import dev.pmcb.dispatch.process.ProcessRunner
import java.io.IOException
import java.io.PrintStream
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.time.Clock
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private const val USAGE = "usage: dispatch.sh <machine file> install|run|once|status|cleanup|hold|release <ticket>"
private val folders = listOf("tickets", "state", "logs", "events", "rules")

private class Refusal(message: String, cause: Throwable? = null) : Exception(message, cause)

internal fun refuse(message: String): Nothing = throw Refusal(message)

class Cli(runner: ProcessRunner, clock: Clock, environment: Map<String, String>, private val errors: PrintStream) {
    private val loader = ConfigLoader(runner, clock, environment.filterKeys { it == "HOME" }, errors)

    @Suppress("CaughtExceptionLogging") // -- this prints the message for the user, as die does in dispatch.sh
    fun run(arguments: List<String>): Int =
        try {
            execute(arguments)
            0
        } catch (refusal: Refusal) {
            errors.println("dispatch: ${refusal.message}")
            1
        }

    private fun execute(arguments: List<String>) {
        if (arguments.size < 2) refuse(USAGE)
        val (machineFile, command) = arguments
        val config = loader.load(machineFile, command)
        when (command) {
            "install" -> install(config)
            "run", "once", "status", "cleanup", "hold", "release" -> refuse("not ported yet: $command")
            else -> refuse(USAGE)
        }
    }

    private fun install(config: Config) {
        val queue = config.home.resolve("queue.txt")
        orRefuse("could not create the state directories") {
            (folders.map(config.home::resolve) + listOfNotNull(config.worktrees, config.slots)).forEach {
                it.createDirectories()
            }
        }
        orRefuse("could not create $queue") { queue.writeText("", Charsets.UTF_8, CREATE, APPEND) }
    }

    private fun orRefuse(message: String, action: () -> Unit) =
        try {
            action()
        } catch (error: IOException) {
            throw Refusal(message, error)
        }
}
