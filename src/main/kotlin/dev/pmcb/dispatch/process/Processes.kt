package dev.pmcb.dispatch.process

import dev.pmcb.dispatch.entries
import java.io.File
import java.io.IOException
import kotlin.jvm.optionals.getOrNull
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
        withWords(session) { words ->
            session in words.dropWhile { it != "-p" }
        }

    fun jobOf(session: String): Long? =
        withWords(session) { words -> words.dropWhile { it != "--session" }.any { "\"$session\"" in it } }.firstOrNull()

    fun stop(pids: List<Long>): Boolean {
        val roots = pids.mapNotNull { ProcessHandle.of(it).getOrNull() }
        val zombies = mutableSetOf<ProcessHandle>()
        return endWithDescendants(isAlive = { it.isAlive && (!isZombie(it) || zombies.add(it)) }) { roots }
    }

    private fun isZombie(process: ProcessHandle): Boolean {
        if (bootFile.exists()) return startOf(process.pid()) == null
        val info = process.info()
        return info.command().isEmpty && info.user() == ProcessHandle.current().info().user()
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
