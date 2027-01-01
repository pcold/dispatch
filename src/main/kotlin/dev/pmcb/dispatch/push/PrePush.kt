package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.Refusal
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.refuse
import java.io.IOException
import java.io.PrintStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.file.Path
import java.time.Clock
import kotlin.io.path.exists
import kotlin.io.path.isExecutable
import kotlin.io.path.readText
import kotlin.io.path.writeText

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

internal data class Head(val commit: String, val branch: String)

internal class PrePush(
    private val runner: ProcessRunner,
    private val environment: () -> HookEnvironment,
    private val clock: Clock,
    private val errors: PrintStream,
) {
    @Suppress("CaughtExceptionLogging") // -- this prints the message for the session
    fun run(push: Push): Int {
        val message =
            try {
                return check(push, environment())
            } catch (refusal: Refusal) {
                refusal.message
            } catch (error: IOException) {
                "refused to push, because of a file error: $error"
            }
        errors.println("dispatch: $message")
        return 1
    }

    private fun check(push: Push, environment: HookEnvironment): Int {
        val heads = headsOf(push, environment)
        val pushes = PushCount(environment, push.remote)
        val new = pushes.newOf(heads).takeUnless { dryRun.containsMatchIn(push.command) }
        if (new != null) pushes.requireRoom()
        val exitCode = runProjectHook(push, environment.directory)
        if (exitCode != 0) return exitCode
        val reviews = Reviews(runner, environment, clock, errors)
        val hasLocalReview = environment.settings[Setting.LOCAL_REVIEW] != null
        heads.forEach { head ->
            if (hasLocalReview) {
                LocalReview(runner, environment, reviews, errors, head).check()
            } else if (new != null) {
                reviews.requireRoom(head.branch)
            }
        }
        new?.let(pushes::count)
        return 0
    }

    private fun headsOf(push: Push, environment: HookEnvironment): List<Head> {
        val lines = push.refs.removeSuffix("\n").takeIf { it.isNotEmpty() || push.refs.isNotEmpty() }?.lines().orEmpty()
        if (lines.isEmpty()) return emptyList()
        val question = listOf("git", "ls-remote", "--symref", push.url, "HEAD")
        val answer = runner.run(Command(question, directory = environment.directory))
        errors.print(answer.errors)
        if (!answer.succeeded) refuse("refused to push to ${push.remote}: could not read its default branch")
        val defaultBranches = answer.output.lines()
        return lines.mapNotNull { line ->
            val fields = line.split(' ')
            if (fields.size < REF_FIELDS) refuse("refused to push to ${push.remote}: git named no ref in \"$line\"")
            val (commit, ref) = fields.takeLast(REF_FIELDS - 1)
            val branch = ref.removePrefix(BRANCHES)
            when {
                branch == ref -> null
                branch == environment.settings[Setting.BASE_BRANCH] || "ref: $ref\tHEAD" in defaultBranches ->
                    refuse("refused to push to $branch. Push to the ticket's own branch.")
                commit.all { it == '0' } -> null
                else -> Head(commit, branch)
            }
        }
    }

    private fun runProjectHook(push: Push, directory: Path): Int {
        val hook = directory.resolve(push.projectHook)
        if (!hook.isExecutable()) return 0
        val words = listOf("$hook", push.remote, push.url)
        val outcome = runner.run(Command(words, directory = directory, input = push.refs))
        errors.print(outcome.output + outcome.errors)
        return outcome.exitCode ?: 1
    }
}

private class PushCount(private val environment: HookEnvironment, private val remote: String) {
    private val file = environment.guard.resolve("pushes")
    private val cap = environment.settings[Setting.CI_CAP]

    fun newOf(heads: List<Head>): String? {
        val counted = counted()
        return heads.lastOrNull { it.commit !in counted }?.commit
    }

    fun requireRoom() = requireRoom(counted())

    fun count(head: String) =
        locked(file) { channel ->
            val counted = headsIn(Channels.newInputStream(channel).readBytes().decodeToString())
            if (head !in counted) {
                requireRoom(counted)
                channel.write(ByteBuffer.wrap("$head\n".toByteArray()))
            }
        }

    private fun counted(): List<String> = if (file.exists()) headsIn(file.readText()) else emptyList()

    private fun headsIn(text: String): List<String> = text.lines().filter { it.isNotEmpty() }

    private fun requireRoom(counted: List<String>) {
        if (counted.size < cap) return
        environment.guard.resolve("refused").writeText("of CI_CAP=$cap\n")
        val why = "the ticket has used its $cap pushes (CI_CAP)"
        refuse("refused to push to $remote: $why. End with DISPATCH_RESULT: parked review-cap")
    }
}
