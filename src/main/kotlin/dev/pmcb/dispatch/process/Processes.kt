package dev.pmcb.dispatch.process

import dev.pmcb.dispatch.entries
import java.io.File
import java.io.IOException
import kotlin.jvm.optionals.getOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

private const val FIRST_PROCESS = 1L
private const val START = 19
private const val STOP_CHECKS = 25
private const val STOP_PAUSE = 200L
private val endedStates = setOf("Z", "X")

internal class Processes(private val proc: File = File("/proc")) {
    private val bootFile = proc.resolve("sys/kernel/random/boot_id")

    fun bootId(): String? = if (bootFile.exists()) bootFile.readText().trim() else startInstantOf(FIRST_PROCESS)

    fun startOf(pid: Long): String? = if (bootFile.exists()) startTicksOf(pid) else startInstantOf(pid)

    fun ofSession(session: String): List<Long> =
        withWords(session) { words ->
            session in words.dropWhile { it != "-p" }
        }

    fun jobOf(session: String): Long? =
        withWords(session) { words -> words.dropWhile { it != "--session" }.any { "\"$session\"" in it } }.firstOrNull()

    fun stop(pids: List<Long>): Boolean {
        val starts = mutableMapOf<ProcessHandle, String?>()

        fun add(process: ProcessHandle) {
            starts.getOrPut(process) { startOf(process.pid()) }
        }

        fun living() = starts.filter { (process, start) -> start != null && startOf(process.pid()) == start }.keys

        fun livingTree(): Set<ProcessHandle> {
            living().flatMap { it.descendants().toList() }.forEach(::add)
            return living()
        }

        pids.mapNotNull { ProcessHandle.of(it).getOrNull() }.forEach(::add)
        return listOf(ProcessHandle::destroy, ProcessHandle::destroyForcibly).any { signal ->
            livingTree().forEach { signal(it) }
            (1..STOP_CHECKS).any { livingTree().isEmpty() || false.also { Thread.sleep(STOP_PAUSE) } }
        }
    }

    private fun withWords(session: String, matches: (List<String>) -> Boolean): List<Long> =
        if (session.isBlank()) emptyList() else pids().filter { matches(wordsOf(it)) }

    private fun pids(): List<Long> =
        if (bootFile.exists()) {
            proc.entries().mapNotNull { it.name.toLongOrNull() }
        } else {
            ProcessHandle.allProcesses().map { it.pid() }.toList()
        }

    private fun wordsOf(pid: Long): List<String> =
        if (bootFile.exists()) {
            textOf("$pid/cmdline").orEmpty().split('\u0000')
        } else {
            ProcessHandle.of(pid).flatMap { it.info().arguments() }.map { it.toList() }.orElse(emptyList())
        }

    private fun startInstantOf(pid: Long): String? =
        ProcessHandle.of(pid).flatMap { it.info().startInstant() }.map { "$it" }.orElse(null)

    private fun startTicksOf(pid: Long): String? {
        val fields = textOf("$pid/stat")?.substringAfterLast(") ")?.split(' ') ?: return null
        return fields.getOrNull(START).takeUnless { fields.firstOrNull() in endedStates }
    }

    private fun textOf(name: String): String? {
        val file = proc.resolve(name)
        return try {
            file.takeIf { it.exists() }?.readText()
        } catch (failure: IOException) {
            if (file.exists()) throw failure
            null
        }
    }
}

internal fun timeAwake(): Duration = System.nanoTime().nanoseconds
