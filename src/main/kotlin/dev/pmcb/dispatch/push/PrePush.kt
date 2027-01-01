package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.Refusal
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.github.isBranchOf
import dev.pmcb.dispatch.http.HttpTransport
import dev.pmcb.dispatch.http.SystemHttpTransport
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.refuse
import java.io.IOException
import java.io.PrintStream
import java.nio.file.Path
import kotlin.io.path.isExecutable
import kotlin.io.path.name

private const val BRANCHES = "refs/heads/"
private const val REF_FIELDS = 4
private val dryRun = Regex("(^| )(--dry[a-z-]*|-[a-zA-Z]*n[a-zA-Z]*)( |$)")

internal data class Push(
    val command: String,
    val projectHook: Path,
    val remote: String,
    val url: String,
    val refs: String,
)

internal class PrePush(
    private val runner: ProcessRunner,
    private val variables: Map<String, String>,
    private val directory: Path,
    private val errors: PrintStream,
    private val transport: HttpTransport = SystemHttpTransport(),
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
        val guard = Path.of(valueOf("DISPATCH_PUSH_GUARD"))
        val settings = settings()
        val heads = headsOf(push, settings[Setting.BASE_BRANCH], ticket = guard.name)
        if (heads.isNotEmpty() && !variables["DISPATCH_LOCAL_REVIEW"].isNullOrEmpty()) {
            refuse("refused to push to ${push.remote}: this hook cannot run the local review (LOCAL_REVIEW) yet")
        }
        val pushes = PushCount(guard, settings[Setting.CI_CAP], push.remote)
        val isDryRun = dryRun.containsMatchIn(push.command)
        val new = pushes.newOf(heads).takeUnless { isDryRun }
        if (new != null) pushes.requireRoom()
        val exitCode = runProjectHook(push)
        if (exitCode != 0 || heads.isEmpty() || isDryRun) return exitCode
        val reviews = Reviews(runner, transport, settings, guard, push.remote, errors)
        val history = reviews.update()
        if (new != null) {
            reviews.requireRoom(history)
            pushes.count(new)
        }
        return 0
    }

    private fun settings(): Settings {
        val required = listOf(Setting.BASE_BRANCH, Setting.GH_REPO).associateWith { valueOf("DISPATCH_${it.name}") }
        val caps = listOf(Setting.CI_CAP, Setting.REVIEW_CAP)
        val optional = caps.associateWith { variables["DISPATCH_${it.name}"].orEmpty() }
        val key = variables["LINEAR_API_KEY"].orEmpty()
        return Settings(required + optional + (Setting.LINEAR_API_KEY to key)).apply {
            (required.keys + caps).forEach(::validate)
        }
    }

    private fun valueOf(name: String): String =
        variables[name].orEmpty().ifEmpty { refuse("refused to push, because $name is not set") }

    private fun headsOf(push: Push, baseBranch: String, ticket: String): List<String> {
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
            if (ref.startsWith(BRANCHES) && !isBranchOf(ticket, ref.removePrefix(BRANCHES))) {
                val why = "${ref.removePrefix(BRANCHES)}, because it is not a branch of $ticket"
                refuse("refused to push to $why. Push to the ticket's own branch.")
            }
            val isDeletion = commit.all { it == '0' }
            commit.takeIf { ref.startsWith(BRANCHES) && !isDeletion }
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
