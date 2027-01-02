package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.FakeLinear
import dev.pmcb.dispatch.OwnComment
import dev.pmcb.dispatch.Run
import dev.pmcb.dispatch.TestRepository
import dev.pmcb.dispatch.git.BRANCH
import dev.pmcb.dispatch.git.GitSandbox
import dev.pmcb.dispatch.git.gitSandbox
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.json
import dev.pmcb.dispatch.github.own
import dev.pmcb.dispatch.github.page
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.state.StateRecord
import dev.pmcb.dispatch.state.TicketState
import dev.pmcb.dispatch.state.commentOf
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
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
private const val COMMENTS = 1000

fun finding(severity: String, place: String = """"path":"a.sh","line":5,""") =
    """{"severity":"$severity",$place"body":"$severity text"}"""

fun result(vararg findings: String, verdict: String = "CLEAN", defects: Int = 0) =
    """{"verdict":"$verdict","defects":$defects,"model":"m","findings":[${findings.joinToString(",")}]}"""

fun defect() = result(finding("DEFECT"), verdict = "BLOCK", defects = 1)

internal data class OpenedPull(
    val number: Int = 7,
    val branch: String = BRANCH,
    val state: String = "OPEN",
    val isFork: Boolean = false,
    val body: String = "Text",
)

internal class PushSandbox(val git: GitSandbox) {
    val guard: Path = git.root.resolve("d/push-guard/ABC-1").createDirectories()
    val pushes: Path = guard.resolve("pushes")
    val refused: Path = guard.resolve("refused")
    private val hookLog = git.root.resolve("hook.log")
    val projectHook: Path = git.root.resolve("repo/.git/hooks/pre-push")
    private val actions = TestRepository(git.root.resolve("actions"))
    val linear = FakeLinear()
    val pulls = mutableListOf<OpenedPull>()
    val comments = mutableMapOf<Int, MutableList<String>>()
    var refusedCall: (List<String>) -> Boolean = { false }
    val calls = mutableListOf<List<String>>()
    var review: (Command) -> Outcome = { Outcome(0, result()) }
    val reviewed = mutableListOf<String>()
    val environment =
        mutableMapOf(
            "PATH" to System.getenv("PATH"),
            "DISPATCH_BASE_BRANCH" to "main",
            "DISPATCH_CI_CAP" to "10",
            "DISPATCH_PUSH_GUARD" to "$guard",
            "DISPATCH_BRANCH_PREFIX" to "dispatch",
            "DISPATCH_GH_REPO" to "example-owner/example-repo",
            "DISPATCH_ENGINE" to "${git.root}/engine",
        )
    private val runner =
        object : ProcessRunner {
            override fun run(command: Command): Outcome {
                val words = command.words.map { if (it == ACTIONS_URL) "${actions.folder}" else it }
                return when (words.first()) {
                    "gh" -> {
                        calls += words
                        val isRefused = refusedCall(words)
                        if (isRefused) Outcome(1, errors = "HTTP 502\n") else Outcome(0, gitHub(words, command.input))
                    }
                    "node" -> review(command).also { reviewed += words[6] }
                    else -> git.repository.runner.run(command.copy(words = words))
                }
            }
        }

    init {
        git.prepare()
    }

    private fun gitHub(words: List<String>, body: String): String {
        val path = words[2]
        return when {
            path == "list" -> listed(words.zipWithNext().toMap())
            path == "view" -> {
                val number = words[3].toInt()
                val first = number * COMMENTS
                val own = comments[number].orEmpty().mapIndexed { at, text -> own(text, "issuecomment-${first + at}") }
                """{"comments":[${own.joinToString(",")}]}"""
            }
            path == "graphql" -> page("body" to json(pulls.first { "pr=${it.number}" in words }.body))
            "PATCH" in words -> {
                val id = path.substringAfterLast('/').toInt()
                "".also { comments.getValue(id / COMMENTS)[id % COMMENTS] = body }
            }
            else -> {
                val number = path.removeSuffix("/comments").substringAfterLast('/').toInt()
                "".also { comments.getOrPut(number, ::mutableListOf) += body }
            }
        }
    }

    private fun listed(filters: Map<String, String>): String {
        val start = filters["--search"]?.removePrefix("head:")
        val found = pulls.filter { if (start == null) it.branch == filters["--head"] else it.branch.startsWith(start) }
        return found.joinToString(",", "[", "]") {
            """{"number":${it.number},"title":"The title","state":"${it.state}","headRefName":"${it.branch}",""" +
                """"baseRefName":"main","headRefOid":"$HEAD","isDraft":true,"isCrossRepository":${it.isFork}}"""
        }
    }

    fun record(vararg records: StateRecord, pull: Int = 7) {
        comments.getOrPut(pull, ::mutableListOf) += commentOf(records.toList())
    }

    fun recorded(pull: Int = 7): TicketState = stateIn(comments[pull].orEmpty())

    fun recordedOnIssue(): TicketState = stateIn(linear.comments.map { it.body })

    private fun stateIn(bodies: List<String>) =
        bodies.fold(TicketState()) { state, body -> state + OwnComment("x", body) }

    fun reviewWith(
        uses: String = "pcold/actions/.github/workflows/claude-review.yml@main",
        file: String = "jobs:\n  review:\n    uses: $uses\n",
    ): String {
        listOf("first", "published").forEach {
            actions.write("claude-review/src/review.ts", it)
            actions.commit()
            if (it == "first") actions.git("tag", "v1")
        }
        environment["DISPATCH_LOCAL_REVIEW"] = WORKFLOW
        return git.commit(WORKFLOW, file)
    }

    fun commit(text: String): String = git.commit("file", text)

    fun push(head: String, command: String = "git push"): Run = pushRefs(line(head), command = command)

    fun pushRefs(vararg lines: String, command: String = "git push", url: String = "${git.origin.folder}"): Run {
        val errors = ByteArrayOutputStream()
        val hook = PrePush(runner, environment, git.folder, PrintStream(errors), linear)
        val push = Push(command, projectHook, "origin", url, lines.joinToString("") { "$it\n" })
        return Run(hook.run(push), errors.toString())
    }

    fun projectHook(script: String, mode: String = "rwx------") {
        projectHook.createParentDirectories().writeText("#!/bin/sh\nexec >> '$hookLog' 2>&1\n$script\n")
        projectHook.setPosixFilePermissions(PosixFilePermissions.fromString(mode))
    }

    fun counted(): List<String> = if (pushes.exists()) pushes.readLines() else emptyList()

    fun hooked(): String = hookLog.readText()
}

fun line(head: String, remote: String = "refs/heads/$BRANCH", local: String = "HEAD") = "$local $head $remote $GONE"

internal fun pushSandbox(test: PushSandbox.() -> Unit) = gitSandbox { PushSandbox(this).test() }
