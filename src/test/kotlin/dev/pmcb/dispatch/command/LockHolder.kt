package dev.pmcb.dispatch.command

import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.SystemProcessRunner
import java.io.RandomAccessFile
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.io.path.Path
import kotlin.io.path.createFile
import kotlin.io.path.exists

private const val PAUSE = 20L
private const val TRIES = 1500

internal fun main(arguments: Array<String>) {
    val (lock, locked, end) = arguments.map(::Path)
    RandomAccessFile(lock.toFile(), "rw").use { file ->
        file.channel.lock()
        locked.createFile()
        eventually { end.exists() }
    }
}

internal fun eventually(condition: () -> Boolean) =
    check((1..TRIES).any { condition() || false.also { Thread.sleep(PAUSE) } }) { "it did not happen in time" }

internal fun whileLocked(lock: Path, test: (release: () -> Unit) -> Unit) {
    val locked = lock.resolveSibling("locked")
    val end = lock.resolveSibling("end")
    val java = Path(System.getProperty("java.home"), "bin", "java")
    val name = "dev.pmcb.dispatch.command.LockHolderKt"
    val words = listOf("$java", "-cp", System.getProperty("java.class.path"), name, "$lock", "$locked", "$end")
    val holder = thread { SystemProcessRunner(emptyMap()).run(Command(words)) }
    val release = { if (!end.exists()) end.createFile() }
    try {
        eventually { locked.exists() }
        test { release() }
    } finally {
        release()
        holder.join()
    }
}
