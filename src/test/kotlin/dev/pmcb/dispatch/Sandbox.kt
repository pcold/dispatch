package dev.pmcb.dispatch

import dev.pmcb.dispatch.process.FakeProcessRunner
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.process.ProcessRunner
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.PrintStream
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.PathWalkOption
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.relativeTo
import kotlin.io.path.walk
import kotlin.io.path.writeText

data class Run(val exitCode: Int, val errors: String)

class TestClock(var now: Instant) : Clock() {
    override fun instant(): Instant = now

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock = this
}

@OptIn(ExperimentalPathApi::class)
class Sandbox : AutoCloseable {
    val root: Path = createTempDirectory("dispatch-test").toRealPath()
    val home: Path = root.resolve("d")
    val clock = TestClock(Instant.parse("2026-01-02T03:04:05.678Z"))
    val git = FakeGit("$root/repo")
    val runner = FakeProcessRunner(mapOf("git" to git::run, "gh" to ::unexpected, "claude" to ::unexpected))
    val environment = mutableMapOf("HOME" to "$root/home")
    val machineFile: Path = root.resolve("machine.sh")

    init {
        root.resolve("prompt.md").writeText("Do @@TICKET@@ on @@BRANCH@@. Gate: @@GATES@@\n")
        machine("REPO_DIR=\"$root/repo\"", "DISPATCH_HOME=\"$home\"", "WORKTREE_ROOT=\"$root/wt\"")
        config(
            "LINEAR_TEAM=ABC",
            "GH_REPO=example-owner/example-repo",
            "PROMPT_FILE=\"$root/prompt.md\"",
            "LOCAL_REVIEW=",
            """GATES='make a && make "b|c" \\1'""",
        )
    }

    fun machine(vararg lines: String) = lines.forEach { machineFile.toFile().appendText("$it\n") }

    fun config(vararg lines: String) = lines.forEach { git.publishedConfig += "$it\n" }

    fun dispatch(vararg arguments: String): Run = dispatchWith(listOf("$machineFile") + arguments)

    fun dispatchWith(arguments: List<String>): Run {
        val errors = ByteArrayOutputStream()
        val console = Console(PrintStream(OutputStream.nullOutputStream()), PrintStream(errors))
        val cli = Cli(runner, clock, environment, console)
        return Run(cli.run(arguments), errors.toString())
    }

    internal fun load(command: String = "install", runner: ProcessRunner = this.runner): Settings =
        ConfigLoader(runner, clock, environment, System.err).load("$machineFile", command)

    fun treeOf(folder: Path): List<String> =
        folder.walk(PathWalkOption.INCLUDE_DIRECTORIES).map {
            "${it.relativeTo(folder)}"
        }.filter { it.isNotEmpty() }.sorted().toList()

    override fun close() = root.deleteRecursively()
}

fun sandbox(test: Sandbox.() -> Unit) = Sandbox().use(test)

private fun unexpected(words: List<String>): Outcome = Outcome(1, errors = "unexpected command: $words\n")
