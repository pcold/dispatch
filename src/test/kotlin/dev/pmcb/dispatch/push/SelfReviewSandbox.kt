package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.Console
import dev.pmcb.dispatch.TestClock
import dev.pmcb.dispatch.git.GitSandbox
import dev.pmcb.dispatch.git.gitSandbox
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.process.SystemProcessRunner
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

private val launcher = Path.of(checkNotNull(System.getProperty("launcher")))

internal class SelfReviewSandbox(val git: GitSandbox) {
    val home: Path = git.root.resolve("d")
    val guard: Path = home.resolve("push-guard/ABC-1").createDirectories()
    private val clock = TestClock(Instant.parse("2027-01-01T10:00:00.5Z"))
    private val records = guard.resolve("self-reviews")
    private val pushes = guard.resolve("pushes")
    var directory: Path
    var claude: (Command) -> Outcome = { error("the session has no answer") }
    val reviews = mutableListOf<Command>()
    val environment =
        mutableMapOf(
            "PATH" to "/usr/bin:/bin",
            "HOME" to "${git.root}",
            "GIT_CONFIG_NOSYSTEM" to "1",
            "JAVA_HOME" to System.getProperty("java.home"),
            "DISPATCH_PUSH_GUARD" to "$guard",
            "DISPATCH_BASE_BRANCH" to "main",
            "DISPATCH_REVIEW_CONTRACT" to "docs/rules.md",
            "DISPATCH_PERMISSION_MODE" to "bypassPermissions",
            "DISPATCH_HIGH_RISK_PATHS" to "**/auth/** x/** risky",
            "DISPATCH_BLOCKING_LABELS" to "DEFECT,NEEDS JUSTIFICATION",
            "DISPATCH_LOCAL_REVIEW" to "",
        )
    private val runner =
        object : ProcessRunner {
            override fun run(command: Command): Outcome {
                if (command.words.first() != "claude") return git.repository.runner.run(command)
                reviews += command
                return claude(command)
            }
        }

    init {
        git.prepare()
        directory = git.folder
        change("a.sh")
    }

    val log: List<String> get() = home.resolve("dispatch.log").let { if (it.exists()) it.readLines() else emptyList() }
    val recorded: List<String> get() = if (records.exists()) records.readLines() else emptyList()

    fun record(text: String) = records.writeText(text)

    fun pushed(text: String) = pushes.writeText(text)

    fun finds(result: String) {
        claude = { Outcome(0, "a.sh:1 It is wrong.\n\nSELF_REVIEW: $result\n") }
    }

    fun runs(script: String) {
        claude = { SystemProcessRunner(environment).run(it.copy(words = listOf("sh", "-c", script))) }
    }

    fun change(file: String, text: String = "${System.nanoTime()}\n"): String = git.commit(file, text)

    fun review(vararg arguments: String, limit: Duration = 25.minutes): Outcome {
        val output = ByteArrayOutputStream()
        val errors = ByteArrayOutputStream()
        val console = Console(PrintStream(output), PrintStream(errors))
        val review = SelfReview(runner, clock, environment, directory, console, limit)
        return Outcome(review.run(arguments.toList()), "$output", "$errors")
    }

    fun refusal(vararg arguments: String): String {
        val before = reviews.size
        val outcome = review(*arguments)
        check(outcome.exitCode == 3 && reviews.size == before) { "it was not refused: $outcome" }
        val why = outcome.errors.removePrefix("dispatch: refused a self-review: ").removeSuffix("\n")
        val kind = arguments.firstOrNull() ?: "review"
        check(log.last().endsWith(" ABC-1: refused a self-review ($kind): $why")) { log }
        return why
    }

    fun installed(
        vararg arguments: String,
        changes: Map<String, String> = emptyMap(),
        limit: Duration? = null,
    ): Outcome {
        val script = launcher.parent.resolveSibling("self-review.sh")
        val command = Command(listOf("$script") + arguments, changes, git.folder, timeout = limit)
        return SystemProcessRunner(environment).run(command)
    }

    fun script(name: String, text: String): Path {
        val file = git.root.resolve(name)
        file.writeText("#!/bin/sh\n$text\n")
        return file.setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
    }

    fun textOf(name: String): String = git.root.resolve(name).let { if (it.exists()) it.readText().trim() else "" }
}

internal fun selfReviewSandbox(test: SelfReviewSandbox.() -> Unit) = gitSandbox { SelfReviewSandbox(this).test() }
