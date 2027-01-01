package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.Run
import dev.pmcb.dispatch.TestClock
import dev.pmcb.dispatch.TestRepository
import dev.pmcb.dispatch.git.BRANCH
import dev.pmcb.dispatch.git.GitSandbox
import dev.pmcb.dispatch.git.gitSandbox
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.page
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.process.ProcessRunner
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.createParentDirectories
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText

const val GONE = "0000000000000000000000000000000000000000"
const val WORKFLOW = "review.yml"
private const val ACTIONS_URL = "https://github.com/pcold/actions"

fun finding(severity: String, place: String = """"path":"a.sh","line":5,""") =
    """{"severity":"$severity",$place"body":"$severity text"}"""

fun result(vararg findings: String, verdict: String = "CLEAN", defects: Int = 0) =
    """{"verdict":"$verdict","defects":$defects,"model":"m","findings":[${findings.joinToString(",")}]}"""

fun defect() = result(finding("DEFECT"), verdict = "BLOCK", defects = 1)

internal class PushSandbox(val git: GitSandbox) {
    val guard: Path = git.root.resolve("d/push-guard/ABC-1").createDirectories()
    val pushes: Path = guard.resolve("pushes")
    val refused: Path = guard.resolve("refused")
    val records: Path = git.root.resolve("ABC-1.reviews")
    val projectHook: Path = git.root.resolve("repo/.git/hooks/pre-push")
    val actions = TestRepository(git.root.resolve("actions"))
    val environment =
        mutableMapOf(
            "PATH" to System.getenv("PATH"),
            "DISPATCH_BASE_BRANCH" to "main",
            "DISPATCH_CI_CAP" to "10",
            "DISPATCH_REVIEW_CAP" to "5",
            "DISPATCH_GH_REPO" to "example-owner/example-repo",
            "DISPATCH_PUSH_GUARD" to "$guard",
            "DISPATCH_REVIEWS" to "$records",
            "DISPATCH_ENGINE" to "${git.root}/engine",
        )
    val commands = mutableListOf<Command>()
    var listed = "[]"
    var page = page()
    var gitHubIsDown = false
    var review: (Command) -> Outcome = { Outcome(0, result()) }
    val reviewed: List<Command> get() = commands.filter { it.words.first() == "node" }
    private val runner =
        object : ProcessRunner {
            override fun run(command: Command): Outcome {
                commands += command
                val words = command.words.map { if (it == ACTIONS_URL) "${actions.folder}" else it }
                return when (words.first()) {
                    "gh" -> answer(words)
                    "node" -> review(command)
                    else -> git.repository.runner.run(command.copy(words = words))
                }
            }
        }

    init {
        git.prepare()
    }

    private fun answer(words: List<String>): Outcome =
        when {
            gitHubIsDown -> Outcome(1, errors = "HTTP 502\n")
            "list" in words -> Outcome(0, listed)
            else -> Outcome(0, page)
        }

    fun openPullRequest(state: String = "OPEN", fork: Boolean = false, vararg fields: Pair<String, String>) {
        listed =
            """[{"number":7,"title":"The title","state":"$state","headRefName":"$BRANCH","headRefOid":"$HEAD",""" +
            """"isDraft":true,"isCrossRepository":$fork}]"""
        page = page(*fields)
    }

    fun commit(text: String): String = git.commit("file", text)

    fun push(head: String, command: String = "git push"): Run = pushRefs(line(head), command = command)

    fun pushRefs(vararg lines: String, command: String = "git push", url: String = "${git.origin.folder}"): Run {
        val errors = ByteArrayOutputStream()
        val clock = TestClock(Instant.ofEpochSecond(1_000))
        val hook = PrePush(runner, { HookEnvironment(environment, git.folder) }, clock, PrintStream(errors))
        val push = Push(command, projectHook, "origin", url, lines.joinToString("") { "$it\n" })
        return Run(hook.run(push), errors.toString())
    }

    fun projectHook(script: String, mode: String = "rwx------") {
        projectHook.createParentDirectories().writeText("#!/bin/sh\n$script\n")
        projectHook.setPosixFilePermissions(PosixFilePermissions.fromString(mode))
    }

    fun counted(): List<String> = if (pushes.exists()) pushes.readLines() else emptyList()

    fun record(head: String, result: String = result(), vararg more: String) {
        val fields = listOf(""""ticket":"ABC-1"""", """"time":1.5""", """"head":"$head"""") + more
        records.toFile().appendText("{${fields.joinToString(",")},${result.drop(1)}\n")
    }

    fun recorded(): String = records.readText()

    fun reviewWith(
        uses: String = "pcold/actions/.github/workflows/claude-review.yml@main",
        file: String = "jobs:\n  review:\n    uses: $uses\n",
    ): String {
        actions.write("claude-review/src/review.ts", "published")
        actions.commit()
        environment["DISPATCH_LOCAL_REVIEW"] = WORKFLOW
        return git.commit(WORKFLOW, file)
    }
}

fun line(head: String, remote: String = "refs/heads/$BRANCH", local: String = "HEAD") = "$local $head $remote $GONE"

internal fun pushSandbox(test: PushSandbox.() -> Unit) = gitSandbox { PushSandbox(this).test() }
