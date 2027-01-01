package dev.pmcb.dispatch

import java.io.IOException
import java.io.PrintStream
import java.nio.file.Path
import java.time.Clock
import java.time.temporal.ChronoUnit
import kotlin.io.path.isDirectory

internal class EngineLog(private val home: Path, private val clock: Clock, private val errors: PrintStream) {
    @Suppress("CaughtExceptionLogging") // -- as in dispatch.sh, a log that fails does not stop the command
    fun add(message: String) {
        if (!home.isDirectory()) return
        try {
            val time = clock.instant().truncatedTo(ChronoUnit.SECONDS)
            home.resolve("dispatch.log").toFile().appendText("$time $message\n")
        } catch (error: IOException) {
            errors.println("dispatch: could not write dispatch.log: ${error.message}")
        }
    }
}
