package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.Console
import dev.pmcb.dispatch.EngineLog
import dev.pmcb.dispatch.Refusal
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.git.Git
import dev.pmcb.dispatch.git.GitFailure
import dev.pmcb.dispatch.git.orThrow
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.process.isBillingVariable
import dev.pmcb.dispatch.refuse
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.time.Clock
import kotlin.io.path.createTempFile
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

private const val REVIEW = "review"
private const val INTERROGATE = "interrogate"
private const val BLOCKING = "blocking"
private const val REVIEWS_BEFORE_A_PUSH = 2
private const val REFUSED = 3
private const val TIME_LIMIT_EXIT = 124
private val engineVariables =
    mapOf(
        Setting.BASE_BRANCH to "DISPATCH_BASE_BRANCH",
        Setting.REVIEW_CONTRACT to "DISPATCH_REVIEW_CONTRACT",
        Setting.PERMISSION_MODE to "DISPATCH_PERMISSION_MODE",
        Setting.HIGH_RISK_PATHS to "DISPATCH_HIGH_RISK_PATHS",
    )
private val resultLine =
    Regex("^[*`]*SELF_REVIEW: *([a-z]+)", setOf(RegexOption.MULTILINE, RegexOption.UNIX_LINES))
private val blanks = Regex("[ \t]+")

private class EarlierReview(line: String) {
    private val fields = line.trim(' ', '\t').split(blanks)
    val push = fields.firstOrNull()
    val diff = fields.getOrNull(1)
    val isBlocking = fields.drop(2) == listOf(BLOCKING)
}

private class SelfReviewFailure(override val message: String) : Exception(message)

private fun fail(message: String): Nothing = throw SelfReviewFailure(message)

internal class SelfReview(
    private val runner: ProcessRunner,
    private val clock: Clock,
    private val variables: Map<String, String>,
    private val directory: Path,
    private val console: Console,
    private val limit: Duration = 25.minutes,
) {
    private val settings =
        Settings(engineVariables.mapNotNull { (setting, name) -> variables[name]?.let { setting to it } }.toMap())
    private val range = "origin/${settings[Setting.BASE_BRANCH]}...HEAD"

    fun run(arguments: List<String>): Int {
        val kind = arguments.firstOrNull().orEmpty().ifEmpty { REVIEW }
        val guard = variables["DISPATCH_PUSH_GUARD"].orEmpty()
        val isComplete =
            Setting.HIGH_RISK_PATHS in settings &&
                (engineVariables.keys - Setting.HIGH_RISK_PATHS).all { settings.textOf(it).isNotEmpty() }
        val problem =
            when {
                guard.isEmpty() -> "dispatch: self-review.sh runs only in a dispatched session"
                !isComplete -> "dispatch: the engine was updated while it ran. Restart the dispatcher."
                kind != REVIEW && kind != INTERROGATE -> "usage: self-review.sh [interrogate]"
                else -> return runIn(Path.of(guard), kind)
            }
        console.errors.println(problem)
        return 1
    }

    @Suppress("CaughtExceptionLogging") // -- this prints and logs the message
    private fun runIn(guard: Path, kind: String): Int {
        val log = EngineLog(guard.parent.parent, clock, console.errors)
        val ticket = guard.fileName
        val failure =
            try {
                RandomAccessFile(guard.resolve("self-review.lock").toFile(), "rw").use { lock ->
                    lock.channel.lock()
                    review(guard, kind) { log.add("$ticket: $it") }
                }
                return 0
            } catch (refusal: Refusal) {
                log.add("$ticket: refused a self-review ($kind): ${refusal.message}")
                console.errors.println("dispatch: refused a self-review: ${refusal.message}")
                return REFUSED
            } catch (failure: SelfReviewFailure) {
                failure.message
            } catch (failure: GitFailure) {
                failure.message
            } catch (error: IOException) {
                "of a file error: $error"
            }
        log.add("$ticket: a self-review ($kind) failed: $failure")
        console.errors.println("dispatch: the self-review failed: $failure")
        return 1
    }

    private fun review(guard: Path, kind: String, log: (String) -> Unit) {
        if (!variables["DISPATCH_LOCAL_REVIEW"].isNullOrEmpty()) refuse("every push runs the local review already")
        val top = Git(runner, directory).attempt("rev-parse", "--show-toplevel")
        if (!top.succeeded) fail("not in the worktree")
        val worktree = Path.of(top.output.removeSuffix("\n"))
        val git = Git(runner, worktree)
        requireDiff(git)
        val diff = diffId(git, worktree)
        val pushed = linesOf(guard.resolve("pushes")).lastOrNull().orEmpty().trim().ifEmpty { "none" }
        val records = guard.resolve("self-reviews")
        val saved = if (records.exists()) records.readText() else ""
        val earlier = saved.split('\n').map(::EarlierReview).filter { it.push == pushed }
        requireRoom(earlier, diff)
        if (kind == INTERROGATE) requireHighRisk(git)
        log("self-review ${earlier.size + 1} before this push ($kind)")
        val output = outputOfReview(worktree, kind).trimEnd('\n')
        val result = resultLine.findAll(output).lastOrNull()?.groupValues?.last()
        if (result != BLOCKING && result != "clean") {
            console.output.println(output)
            fail("it reported no result")
        }
        val lineEnd = if (saved.isEmpty() || saved.endsWith('\n')) "" else "\n"
        records.writeText("$lineEnd$pushed $diff $result\n", options = arrayOf(CREATE, APPEND))
        console.output.println(output)
    }

    private fun linesOf(file: Path): List<String> = if (file.exists()) file.readLines() else emptyList()

    private fun requireDiff(git: Git) {
        if (git.read("status", "--porcelain", "--untracked-files=no").isNotEmpty()) fail("commit your changes first")
        val diff = git.attempt("diff", "--quiet", range)
        when (diff.exitCode) {
            0 -> fail("there is no diff")
            1 -> return
            else -> fail("git diff failed: ${diff.errors.trim()}")
        }
    }

    private fun diffId(git: Git, worktree: Path): String {
        val file = createTempFile("dispatch-diff")
        return try {
            runner.run(Command(listOf("git", "-C", "$worktree", "diff", range), streamTo = file)).orThrow("diff $range")
            git.read("hash-object", "--no-filters", "$file").trim()
        } finally {
            file.deleteIfExists()
        }
    }

    private fun requireRoom(earlier: List<EarlierReview>, diff: String) {
        if (earlier.size >= REVIEWS_BEFORE_A_PUSH) refuse("there were two before this push already")
        val first = earlier.firstOrNull() ?: return
        if (!first.isBlocking) refuse("the first one before this push found nothing that blocks")
        if (first.diff == diff) refuse("the diff has not changed since the first one")
    }

    private fun requireHighRisk(git: Git) {
        val isHighRisk =
            settings[Setting.HIGH_RISK_PATHS].any {
                git.read("diff", "--name-only", range, "--", ":(glob)$it").isNotEmpty()
            }
        if (isHighRisk) return
        refuse("the diff is not high-risk, because it changes nothing in HIGH_RISK_PATHS")
    }

    private fun outputOfReview(worktree: Path, kind: String): String {
        val mode = if (kind == INTERROGATE) settings[Setting.PERMISSION_MODE] else "default"
        val words = listOf("claude", "-p", "--model", "opus", "--permission-mode", mode)
        val labels = variables["DISPATCH_BLOCKING_LABELS"].orEmpty().split(',').filter { it.isNotEmpty() }
        val prompt = selfReviewPrompt(range, settings[Setting.REVIEW_CONTRACT], labels)
        val input = if (kind == INTERROGATE) "/interrogate\n$prompt" else prompt
        val billing = variables.keys.filter(::isBillingVariable).toSet()
        val outcome =
            runner.run(Command(words, directory = worktree, input = input, timeout = limit, removed = billing))
        console.errors.print(outcome.errors)
        if (!outcome.succeeded) fail("claude ended with exit code ${outcome.exitCode ?: TIME_LIMIT_EXIT}")
        return outcome.output
    }
}
