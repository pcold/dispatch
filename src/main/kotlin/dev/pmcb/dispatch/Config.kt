package dev.pmcb.dispatch

import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.process.ProcessRunner
import java.io.IOException
import java.io.PrintStream
import java.nio.file.Path
import java.time.Clock
import java.time.temporal.ChronoUnit
import kotlin.io.path.isDirectory
import kotlin.io.path.isReadable
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText

private const val PROJECT_FILE = ".dispatch/config.sh"
private val machinePaths = listOf("REPO_DIR", "DISPATCH_HOME", "WORKTREE_ROOT")
private val machineKeys = machinePaths.toSet() + setOf("DISPATCH_WEBHOOK_URL", "DISPATCH_WEBHOOK_SECRET")
private val projectKeys =
    """
    LINEAR_TEAM GH_REPO PROMPT_FILE GATES LOCAL_REVIEW BASE_BRANCH BRANCH_PREFIX MAX_JOBS MODEL MODE PERMISSION_MODE
    BUILD_LOCK LOOP_SLEEP STALL_TIMEOUT JOB_BUDGET PROGRESS_TIMEOUT MAX_TURNS MAX_RESUMES NOTIFY_CMD REVIEW_CHECKS
    FINDINGS_GATE FINDING_LABELS DEFER_NITS RULE_AFTER_DEFECTS RULE_AFTER_NITS RULE_ASSIGNEE RULES_DIR SLOT_DIR
    MACHINE_MAX_JOBS REVIEW_CAP CI_CAP REVIEW_CONTRACT HIGH_RISK_PATHS AUTO_COMPACT_WINDOW PULL_LABEL PULL_STATE
    PULL_OWNER TICKET_TEMPLATE
""".trim().split(Regex("\\s+")).toSet()

internal data class Config(val home: Path, val worktrees: Path, val rules: Path, val slots: Path?)

internal class ConfigLoader(
    private val runner: ProcessRunner,
    private val clock: Clock,
    private val inherited: Values,
    private val errors: PrintStream,
) {
    fun load(machineFile: String, command: String): Config {
        val path = Path.of(machineFile)
        if (!path.isRegularFile() || !path.isReadable()) refuse("cannot read the machine file: $machineFile")
        val machine = loadKeys(machineFile, path.readText(), machineKeys, inherited)
        machinePaths.forEach { key ->
            if (machine[key].isNullOrEmpty()) refuse("config: $key is required in $machineFile")
            requireAbsolute(key, machine)
        }
        val repository = machine.getValue("REPO_DIR")
        val home = Path.of(machine.getValue("DISPATCH_HOME"))
        if (!git(repository, "rev-parse", "--git-dir").succeeded) refuse("config: REPO_DIR is not a git repository")
        val values = loadProject(repository, home, command, machine)
        val required = listOf("LINEAR_TEAM", "GH_REPO", "PROMPT_FILE", "GATES")
        required.find { values[it].isNullOrEmpty() }?.let { refuse("config: $it is required") }
        val advice = "Set it to \"\" to turn the local review off"
        if ("LOCAL_REVIEW" !in values) refuse("config: LOCAL_REVIEW is required. $advice")
        listOf("PROMPT_FILE", "SLOT_DIR", "RULES_DIR").forEach { requireAbsolute(it, values) }
        val prompt = values.getValue("PROMPT_FILE")
        if (command != "install" && !Path.of(prompt).isReadable()) refuse("config: cannot read PROMPT_FILE $prompt")
        val slots = values["SLOT_DIR"]?.ifEmpty { null }?.let(Path::of)
        val rules = values["RULES_DIR"]?.ifEmpty { null }?.let(Path::of) ?: home.resolve("rules")
        return Config(home, Path.of(values.getValue("WORKTREE_ROOT")), rules, slots)
    }

    private fun loadProject(repository: String, home: Path, command: String, machine: Values): Values {
        if (command in setOf("install", "run", "once")) update(repository, home, command)
        val committed = git(repository, "cat-file", "blob", "refs/remotes/origin/HEAD:$PROJECT_FILE")
        val missing = "config: no $PROJECT_FILE on the default branch of origin in $repository"
        if (!committed.succeeded) refuse("$missing. If it is there now, run install")
        return loadKeys(PROJECT_FILE, committed.output, projectKeys, machine)
    }

    private fun update(repository: String, home: Path, command: String) {
        val show = { outcome: Outcome -> errors.print(outcome.errors) }
        val fetched = git(repository, "fetch", "-q", "origin").also(show).succeeded
        if (fetched && git(repository, "remote", "set-head", "origin", "--auto").also(show).succeeded) return
        val message = "could not update $repository, so this uses $PROJECT_FILE as of its last fetch"
        errors.println("dispatch: $message")
        if (home.isDirectory()) log(home, "$command: $message")
    }

    @Suppress("CaughtExceptionLogging") // -- as in dispatch.sh, a log that fails does not stop the command
    private fun log(home: Path, message: String) =
        try {
            val time = clock.instant().truncatedTo(ChronoUnit.SECONDS)
            home.resolve("dispatch.log").toFile().appendText("$time $message\n")
        } catch (error: IOException) {
            errors.println("dispatch: could not write dispatch.log: ${error.message}")
        }

    private fun requireAbsolute(key: String, values: Values) {
        if (!values[key].orEmpty().ifEmpty { "/" }.startsWith("/")) refuse("config: $key must be an absolute path")
    }

    private fun git(repository: String, vararg arguments: String) =
        runner.run(Command(listOf("git", "-C", repository) + arguments))
}
