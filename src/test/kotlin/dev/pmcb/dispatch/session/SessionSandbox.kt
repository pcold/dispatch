package dev.pmcb.dispatch.session

import dev.pmcb.dispatch.git.GitSandbox
import dev.pmcb.dispatch.git.gitSandbox
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.process.SystemProcessRunner
import dev.pmcb.dispatch.push.PushGuard
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal class SessionSandbox(val git: GitSandbox) {
    val guard: Path = git.root.resolve("d/push-guard/ABC-1")
    private val logs = git.root.resolve("d/logs").createDirectories()
    val files = SessionFiles(logs.resolve("ABC-1-1"), git.root.resolve("d/ABC-1.exit"))
    val exitFile = files.exitFile
    val prompt = files.prompt.apply { writeText("Do ABC-1\n") }
    var claude = "cat"
    val started = mutableListOf<Command>()
    val variables =
        mutableMapOf(
            "PATH" to System.getenv("PATH"),
            "HOME" to "${git.root}/no-home",
            "JAVA_HOME" to System.getProperty("java.home"),
            "GIT_CONFIG_NOSYSTEM" to "1",
            "GIT_AUTHOR_NAME" to "t",
            "GIT_AUTHOR_EMAIL" to "t@example.com",
            "GIT_COMMITTER_NAME" to "t",
            "GIT_COMMITTER_EMAIL" to "t@example.com",
            "DISPATCH_ENGINE" to "${Path.of(checkNotNull(System.getProperty("launcher"))).parent.parent}",
            "DISPATCH_BASE_BRANCH" to "main",
            "DISPATCH_PUSH_GUARD" to "$guard",
        )
    val runner =
        object : ProcessRunner {
            override fun run(command: Command): Outcome {
                if (command.words.first() != "claude") return system().run(command)
                started += command
                return system().run(command.copy(words = listOf("sh", "-c", claude) + command.words))
            }
        }

    private fun system() = SystemProcessRunner(variables)

    fun installGuard() = PushGuard(git.repository.runner, git.root.resolve("d"), "ABC-1").install(git.folder)

    fun job() =
        SessionJob(
            worktree = "${git.folder}",
            session = "11111111-2222-4333-a444-555555555555",
            isResumed = false,
            model = "opus",
            permissionMode = "bypassPermissions",
            maxTurns = null,
            mode = "/poteto-mode",
            autoCompactWindow = 200_000,
        )

    fun run(job: SessionJob = job()): Int = run(job.encoded())

    fun run(argument: String): Int = SessionWrapper(runner, variables, files).run(argument)

    fun output(): String = files.output.readText()

    fun errors(): String = files.errors.let { if (it.exists()) it.readText() else "" }

    fun inSession(vararg words: String): Outcome =
        system().run(started.last().copy(words = words.toList(), inputFrom = null, streamTo = null, errorsTo = null))

    fun variablesOfClaude(): Map<String, String> =
        inSession("env").output.lines()
            .filter { '=' in it }
            .associate { it.substringBefore('=') to it.substringAfter('=') }
}

internal fun sessionSandbox(setUp: GitSandbox.() -> Unit = {}, test: SessionSandbox.() -> Unit) =
    gitSandbox {
        setUp()
        prepare(ticket)
        SessionSandbox(this).apply { installGuard() }.test()
    }
