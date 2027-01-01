package dev.pmcb.dispatch

import dev.pmcb.dispatch.command.Cleanup
import dev.pmcb.dispatch.command.Engine
import dev.pmcb.dispatch.command.Status
import dev.pmcb.dispatch.command.TickLock
import dev.pmcb.dispatch.command.isScheduled
import dev.pmcb.dispatch.command.setHold
import dev.pmcb.dispatch.http.HttpTransport
import dev.pmcb.dispatch.http.SystemHttpTransport
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.process.Processes
import java.io.IOException
import java.io.PrintStream
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.time.Clock
import kotlin.io.path.createDirectories

private const val USAGE = "usage: dispatch.sh <machine file> install|run|once|status|cleanup|hold|release <ticket>"
private val folders = listOf("tickets", "state", "logs", "events", "rules")

internal class Refusal(message: String, cause: Throwable? = null) : Exception(message, cause)

internal val commands = setOf("install", "run", "once", "status", "cleanup", "hold", "release")

internal fun refuse(message: String): Nothing = throw Refusal(message)

internal data class Console(val output: PrintStream, val errors: PrintStream)

internal class Cli(
    private val runner: ProcessRunner,
    private val clock: Clock,
    environment: Map<String, String>,
    console: Console,
    private val transport: HttpTransport = SystemHttpTransport(),
    private val processes: Processes = Processes(),
) {
    private val output = console.output
    private val errors = console.errors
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
            "status", "cleanup", "hold", "release" ->
                orRefuse("could not finish $command") {
                    operate(Path.of(machineFile), settings, command, arguments.getOrElse(2) { "" })
                }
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

    private fun operate(machineFile: Path, settings: Settings, command: String, ticket: String) {
        val home = settings[Setting.DISPATCH_HOME]
        val engine = Engine(runner, settings, transport, processes, EngineLog(home, clock, errors)::add)
        val lock = TickLock(home, errors)
        when (command) {
            "cleanup" -> lock.holding(command) { Cleanup(engine, output).run(ticket) }
            "hold", "release" -> lock.holding(command) { engine.setHold(ticket, isHeld = command == "hold") }
            else -> {
                val isScheduled = isScheduled(machineFile, Path.of(settings[Setting.HOME]))
                output.println("tick: ${if (isScheduled) "registered" else "not registered"}")
                output.println("last tick: ${lock.lastTick ?: "never"}")
                Status(engine, errors).lines().forEach(output::println)
            }
        }
    }

    private fun orRefuse(message: String, action: () -> Unit) =
        try {
            action()
        } catch (error: IOException) {
            errors.println("$error")
            throw Refusal(message, error)
        }
}
