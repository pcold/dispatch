package dev.pmcb.dispatch.session

import dev.pmcb.dispatch.FakeLinear
import dev.pmcb.dispatch.Linear
import dev.pmcb.dispatch.Secret
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.git.BRANCH
import dev.pmcb.dispatch.git.GitSandbox
import dev.pmcb.dispatch.git.Ready
import dev.pmcb.dispatch.git.gitSandbox
import dev.pmcb.dispatch.github.known
import dev.pmcb.dispatch.observed.LIVING
import dev.pmcb.dispatch.observed.ObservedSession
import dev.pmcb.dispatch.observed.SessionRecord
import dev.pmcb.dispatch.observed.SessionRecords
import dev.pmcb.dispatch.observed.processesIn
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.process.ProcessRunner
import kotlinx.serialization.json.Json
import java.nio.file.Path
import kotlin.io.path.createParentDirectories
import kotlin.io.path.writeText

internal const val INIT = """echo "{\"type\":\"system\",\"subtype\":\"init\",\"session_id\":\"$3\"}""""

internal class LaunchSandbox(val git: GitSandbox) {
    val home: Path = git.root.resolve("d")
    var engine: Path = git.root.resolve("engine")
    val linear = FakeLinear().apply { issues["ABC-1"] = "unstarted" }
    var key: Secret? = Secret("lin_secret")
    val log = mutableListOf<String>()
    val starts = mutableListOf<Command>()
    var onStart: () -> Outcome = { Outcome(0, "$LIVING\n") }
    var claude = INIT
    val sessions = mutableListOf<String>()
    private val processes = processesIn(git.root.resolve("proc"))
    private val runner =
        object : ProcessRunner {
            override fun run(command: Command): Outcome =
                when (command.words.first()) {
                    "bash" -> onStart().also { starts += command }
                    "claude" -> {
                        sessions += command.words.slice(2..3).joinToString(" ")
                        git.runner.run(command.copy(words = listOf("sh", "-c", claude) + command.words))
                    }
                    else -> git.runner.run(command)
                }
        }

    init {
        git.set(Setting.DISPATCH_HOME, "$home")
        git.set(Setting.GH_REPO, "example-owner/example-repo")
        git.set(Setting.GATES, "make")
        git.set(Setting.LOCAL_REVIEW, "")
    }

    fun inputs(worktree: Path = git.folder) =
        PromptInputs("ABC-1", "Fix the thing\n", "Do @@TICKET@@ on @@BRANCH@@.\n", Ready(BRANCH, worktree))

    fun launch(previous: SessionRecord? = null, inputs: PromptInputs = inputs(), resumes: Int = 0): SessionRecord {
        val linear = Linear(linear, key, log::add)
        return SessionLauncher(runner, git.settings, engine, processes, linear, log::add)
            .launch(inputs, previous, resumes)
    }

    fun saved(): ObservedSession = SessionRecords(git.settings, processes).read().known().own.getValue("ABC-1").known()

    fun job(): SessionJob = Json.decodeFromString(starts.last().words.last())

    fun runJob(): Int {
        val (base, exitFile, job) = starts.last().words.takeLast(3)
        return SessionWrapper(runner, starts.last().environment, SessionFiles(Path.of(base), Path.of(exitFile)))
            .run(job)
    }

    fun write(file: String, text: String = "") = home.resolve(file).createParentDirectories().writeText(text)
}

internal fun launchSandbox(test: LaunchSandbox.() -> Unit) =
    gitSandbox {
        prepare()
        LaunchSandbox(this).test()
    }
