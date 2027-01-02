package dev.pmcb.dispatch

import dev.pmcb.dispatch.process.SystemProcessRunner
import dev.pmcb.dispatch.process.endWithJob
import dev.pmcb.dispatch.push.PrePush
import dev.pmcb.dispatch.push.Push
import dev.pmcb.dispatch.push.SelfReview
import dev.pmcb.dispatch.session.SessionFiles
import dev.pmcb.dispatch.session.SessionWrapper
import java.nio.file.Path
import java.time.Clock
import kotlin.system.exitProcess

fun main(arguments: Array<String>) {
    val environment = System.getenv()
    val runner = SystemProcessRunner(environment)
    val directory = Path.of("").toAbsolutePath()
    val console = Console(System.out, System.err)
    val exitCode =
        when (arguments.firstOrNull()) {
            "--pre-push" -> {
                val (command, hook, remote, url) = arguments.drop(1)
                val push = Push(command, Path.of(hook), remote, url, System.`in`.readBytes().decodeToString())
                PrePush(runner, environment, directory, System.err).run(push)
            }

            "--self-review" -> {
                endWithJob(environment["DISPATCH_JOB_PID"].orEmpty()) {
                    System.err.println("dispatch: stopped the self-review, because the job has ended")
                }
                SelfReview(runner, Clock.systemUTC(), environment, directory, console).run(arguments.drop(1))
            }

            "--session" -> {
                val (base, exitFile) = arguments.drop(1).map(Path::of)
                val files = SessionFiles(base, exitFile)
                SessionWrapper(runner, environment, files).run(arguments.getOrElse(3) { "" })
            }

            else -> Cli(runner, Clock.systemUTC(), environment, console).run(arguments.toList())
        }
    exitProcess(exitCode)
}
