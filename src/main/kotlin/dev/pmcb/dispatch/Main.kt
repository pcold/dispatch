package dev.pmcb.dispatch

import dev.pmcb.dispatch.process.SystemProcessRunner
import dev.pmcb.dispatch.push.PrePush
import dev.pmcb.dispatch.push.Push
import dev.pmcb.dispatch.session.SessionFiles
import dev.pmcb.dispatch.session.SessionWrapper
import java.nio.file.Path
import java.time.Clock
import kotlin.system.exitProcess

fun main(arguments: Array<String>) {
    val environment = System.getenv()
    val runner = SystemProcessRunner(environment)
    val exitCode =
        when (arguments.firstOrNull()) {
            "--pre-push" -> {
                val (command, hook, remote, url) = arguments.drop(1)
                val push = Push(command, Path.of(hook), remote, url, System.`in`.readBytes().decodeToString())
                PrePush(runner, environment, Path.of("").toAbsolutePath(), System.err).run(push)
            }

            "--session" -> {
                val (base, exitFile) = arguments.drop(1).map(Path::of)
                val files = SessionFiles(base, exitFile)
                SessionWrapper(runner, environment, files).run(arguments.getOrElse(3) { "" })
            }

            else -> {
                val console = Console(System.out, System.err)
                Cli(runner, Clock.systemUTC(), environment, console).run(arguments.toList())
            }
        }
    exitProcess(exitCode)
}
