package dev.pmcb.dispatch

import dev.pmcb.dispatch.process.SystemProcessRunner
import dev.pmcb.dispatch.push.PrePush
import dev.pmcb.dispatch.push.Push
import java.nio.file.Path
import java.time.Clock
import kotlin.system.exitProcess

fun main(arguments: Array<String>) {
    val environment = System.getenv()
    val runner = SystemProcessRunner(environment)
    val exitCode =
        if (arguments.firstOrNull() == "--pre-push") {
            val (command, hook, remote, url) = arguments.drop(1)
            val push = Push(command, Path.of(hook), remote, url, System.`in`.readBytes().decodeToString())
            PrePush(runner, environment, Path.of("").toAbsolutePath(), System.err).run(push)
        } else {
            Cli(runner, Clock.systemUTC(), environment, Console(System.out, System.err)).run(arguments.toList())
        }
    exitProcess(exitCode)
}
