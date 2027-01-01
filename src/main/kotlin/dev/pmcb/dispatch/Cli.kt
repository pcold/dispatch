package dev.pmcb.dispatch

import dev.pmcb.dispatch.process.ProcessRunner
import java.io.IOException
import java.io.PrintStream
import java.nio.file.InvalidPathException
import java.time.Clock
import kotlin.io.path.createDirectories

private const val USAGE = "usage: dispatch.sh <machine file> install|run|once|status|cleanup|hold|release <ticket>"
private val folders = listOf("tickets", "state", "logs", "events", "rules")

internal class Refusal(message: String, cause: Throwable? = null) : Exception(message, cause)

internal val commands = setOf("install", "run", "once", "status", "cleanup", "hold", "release")

internal fun refuse(message: String): Nothing = throw Refusal(message)

class Cli(runner: ProcessRunner, clock: Clock, environment: Map<String, String>, private val errors: PrintStream) {
    private val loader = ConfigLoader(runner, clock, environment, errors)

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
        val settings = loader.load(machineFile, command)
        when (command) {
            "install" -> install(settings)
            in commands -> refuse("not ported yet: $command")
            else -> refuse(USAGE)
        }
    }

    private fun install(settings: Settings) {
        val home = settings[Setting.DISPATCH_HOME]
        val queue = home.resolve("queue.txt")
        val outside = listOfNotNull(settings[Setting.WORKTREE_ROOT], settings[Setting.SLOT_DIR])
        val all = folders.map(home::resolve) + outside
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
