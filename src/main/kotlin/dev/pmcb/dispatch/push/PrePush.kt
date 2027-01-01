package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.Refusal
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.refuse
import java.io.IOException
import java.io.PrintStream
import java.nio.file.Path
import kotlin.io.path.isExecutable

private const val BRANCHES = "refs/heads/"
private const val REF_FIELDS = 4
private val required = listOf(Setting.BASE_BRANCH, Setting.GH_REPO)
private val optional = listOf(Setting.CI_CAP, Setting.REVIEW_CAP, Setting.LOCAL_REVIEW)
private val dryRun = Regex("(^| )(--dry[a-z-]*|-[a-zA-Z]*n[a-zA-Z]*)( |$)")

internal data class Push(
    val command: String,
    val projectHook: Path,
    val remote: String,
    val url: String,
    val refs: String,
)

internal data class Head(val commit: String, val branch: String)

internal class PrePush(
    private val runner: ProcessRunner,
    private val variables: Map<String, String>,
    private val directory: Path,
    private val errors: PrintStream,
) {
    @Suppress("CaughtExceptionLogging") // -- this prints the message for the session
    fun run(push: Push): Int {
        val message =
            try {
                return check(push)
            } catch (refusal: Refusal) {
                refusal.message
            } catch (error: IOException) {
                "refused to push, because of a file error: $error"
            }
        errors.println("dispatch: $message")
        return 1
    }

    private fun check(push: Push): Int {
        val settings =
            Settings(
                required.associateWith { valueOf("DISPATCH_${it.name}") } +
                    optional.associateWith { variables["DISPATCH_${it.name}"].orEmpty() },
            ).apply { (required + optional).forEach(::validate) }
        val guard = Path.of(valueOf("DISPATCH_PUSH_GUARD"))
        val engine = settings[Setting.LOCAL_REVIEW]?.let { Path.of(valueOf("DISPATCH_ENGINE")) }
        val heads = headsOf(push, settings[Setting.BASE_BRANCH])
        val pushes = PushCount(guard, settings[Setting.CI_CAP], push.remote)
        val new = pushes.newOf(heads.map { it.commit }).takeUnless { dryRun.containsMatchIn(push.command) }
        if (new != null) pushes.requireRoom()
        val exitCode = runProjectHook(push)
        if (exitCode != 0) return exitCode
        val reviews = Reviews(runner, settings, guard, directory, push.remote, heads.map { it.branch }, errors)
        if (engine != null) {
            heads.forEach {
                LocalReview(runner, settings, variables, directory, engine, reviews, errors, it).check()
            }
        } else if (heads.isNotEmpty()) {
            reviews.read().let { if (new != null) reviews.requireRoom(it) }
        }
        if (new != null) pushes.count(new)
        return 0
    }

    private fun valueOf(name: String): String =
        variables[name].orEmpty().ifEmpty { refuse("refused to push, because $name is not set") }

    private fun headsOf(push: Push, baseBranch: String): List<Head> {
        if (push.refs.isEmpty()) return emptyList()
        val question = listOf("git", "ls-remote", "--symref", push.url, "HEAD")
        val answer = runner.run(Command(question, directory = directory))
        errors.print(answer.errors)
        if (!answer.succeeded) refuse("refused to push to ${push.remote}: could not read its default branch")
        val defaultBranches = answer.output.lines()
        return push.refs.removeSuffix("\n").lines().mapNotNull { line ->
            val fields = line.split(' ')
            if (fields.size < REF_FIELDS) refuse("refused to push to ${push.remote}: git named no ref in \"$line\"")
            val (commit, ref) = fields.takeLast(REF_FIELDS - 1)
            if (ref == BRANCHES + baseBranch || "ref: $ref\tHEAD" in defaultBranches) {
                refuse("refused to push to ${ref.removePrefix(BRANCHES)}. Push to the ticket's own branch.")
            }
            val isDeletion = commit.all { it == '0' }
            Head(commit, ref.removePrefix(BRANCHES)).takeIf { ref.startsWith(BRANCHES) && !isDeletion }
        }
    }

    private fun runProjectHook(push: Push): Int {
        val hook = directory.resolve(push.projectHook)
        if (!hook.isExecutable()) return 0
        val words = listOf("$hook", push.remote, push.url)
        val outcome = runner.run(Command(words, directory = directory, input = push.refs, inheritsOutput = true))
        errors.print(outcome.errors)
        return outcome.exitCode ?: 1
    }
}
