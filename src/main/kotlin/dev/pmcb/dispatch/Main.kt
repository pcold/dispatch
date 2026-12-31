package dev.pmcb.dispatch

import dev.pmcb.dispatch.process.SystemProcessRunner
import java.time.Clock
import kotlin.system.exitProcess

fun main(arguments: Array<String>) {
    val environment = System.getenv()
    val cli = Cli(SystemProcessRunner(environment), Clock.systemUTC(), environment, System.err)
    exitProcess(cli.run(arguments.toList()))
}
