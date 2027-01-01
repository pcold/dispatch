package dev.pmcb.dispatch.command

import java.io.PrintStream
import java.io.RandomAccessFile
import java.nio.file.Path
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.io.path.createDirectories

internal class TickLock(private val home: Path, private val errors: PrintStream) {
    private val file = home.resolve("tick.lock").toFile()

    val lastTick: Instant?
        get() =
            file.takeIf { it.length() > 0 }
                ?.let { Instant.ofEpochMilli(it.lastModified()).truncatedTo(ChronoUnit.SECONDS) }

    fun holding(command: String, action: () -> Unit) {
        home.createDirectories()
        RandomAccessFile(file, "rw").use { opened ->
            if (opened.channel.tryLock() == null) {
                errors.println("dispatch: a tick or another command is running, so $command waits")
                opened.channel.lock()
            }
            action()
        }
    }
}
