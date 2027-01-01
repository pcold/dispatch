package dev.pmcb.dispatch.process

import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

private const val FIRST_PROCESS = 1L
private const val START = 19
private val endedStates = setOf("Z", "X")

internal class Processes(private val proc: File = File("/proc")) {
    private val bootFile = proc.resolve("sys/kernel/random/boot_id")

    fun bootId(): String? = if (bootFile.exists()) bootFile.readText().trim() else startInstantOf(FIRST_PROCESS)

    fun startOf(pid: Long): String? = if (bootFile.exists()) startTicksOf(pid) else startInstantOf(pid)

    fun ofSession(session: String): List<Long> =
        if (session.isBlank()) {
            emptyList()
        } else {
            ProcessHandle.allProcesses().toList().filter { it.isSession(session) }.map { it.pid() }
        }

    private fun startInstantOf(pid: Long): String? =
        ProcessHandle.of(pid).flatMap { it.info().startInstant() }.map { "$it" }.orElse(null)

    private fun startTicksOf(pid: Long): String? {
        val stat = proc.resolve("$pid/stat").takeIf { it.exists() } ?: return null
        val fields = stat.readText().substringAfterLast(") ").split(' ')
        return fields.getOrNull(START).takeUnless { fields.firstOrNull() in endedStates }
    }
}

internal fun timeAwake(): Duration = System.nanoTime().nanoseconds

private fun ProcessHandle.isSession(session: String): Boolean =
    session in info().arguments().orElse(emptyArray()).dropWhile { it != "-p" }
