package dev.pmcb.dispatch.process

import kotlin.system.exitProcess

internal fun endWithJob(pid: String, report: () -> Unit) {
    val killDescendants = Thread { ProcessHandle.current().descendants().forEach { it.destroyForcibly() } }
    Runtime.getRuntime().addShutdownHook(killDescendants)
    if (pid.isEmpty()) return
    val end = {
        report()
        exitProcess(1)
    }
    val job = pid.toLongOrNull()?.let { ProcessHandle.of(it).orElse(null) } ?: end()
    job.onExit().thenRun { end() }
}
