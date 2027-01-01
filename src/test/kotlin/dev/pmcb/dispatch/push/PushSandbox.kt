package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.OwnComment
import dev.pmcb.dispatch.Run
import dev.pmcb.dispatch.TestRepository
import dev.pmcb.dispatch.git.BRANCH
import dev.pmcb.dispatch.git.GitSandbox
import dev.pmcb.dispatch.git.gitSandbox
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.nodes
import dev.pmcb.dispatch.github.own
import dev.pmcb.dispatch.github.page
import dev.pmcb.dispatch.github.review
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.state.StateRecord
import dev.pmcb.dispatch.state.TicketState
import dev.pmcb.dispatch.state.commentsOf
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

fun finding(severity: String, place: String = """"path":"a.sh","line":5,""") =
    """{"severity":"$severity",$place"body":"$severity text"}"""

fun result(vararg findings: String, verdict: String = "CLEAN", defects: Int = 0) =
    """{"verdict":"$verdict","defects":$defects,"model":"m","findings":[${findings.joinToString(",")}]}"""

fun defect() = result(finding("DEFECT"), verdict = "BLOCK", defects = 1)

fun ciReviews(number: Int): Pair<String, String> =
    "comments" to nodes(review("<!-- claude-review -->\n<!-- claude-review-history: $number 0 x -->"))

internal class PushSandbox(val git: GitSandbox) {
    val guard: Path = git.root.resolve("d/push-guard/ABC-1").createDirectories()
    val pushes: Path = guard.resolve("pushes")
    val refused: Path = guard.resolve("refused")
    private val hookLog = git.root.resolve("hook.log")
    val waiting: Path = guard.resolve("reviews")
    val projectHook: Path = git.root.resolve("repo/.git/hooks/pre-push")
    private val actions = TestRepository(git.root.resolve("actions"))
    val environment =
        mutableMapOf(
            "PATH" to System.getenv("PATH"),
            "DISPATCH_BASE_BRANCH" to "main",
            "DISPATCH_CI_CAP" to "10",
            "DISPATCH_PUSH_GUARD" to "$guard",
            "DISPATCH_GH_REPO" to "example-owner/example-repo",
            "DISPATCH_ENGINE" to "${git.root}/engine",
        )
    val comments = mutableMapOf<Int, MutableList<String>>()
    private val pulls = mutableMapOf<Int, String>()
    private val pages = mutableMapOf<Int, String>()
    var gitHubAnswer: Outcome? = null
    var branchesAnswer: Outcome? = null
    var review: (Command) -> Outcome = { Outcome(0, result()) }
    val reviewed = mutableListOf<String>()
    private val runner =
        object : ProcessRunner {
            override fun run(command: Command): Outcome {
                val words = command.words.map { if (it == ACTIONS_URL) "${actions.folder}" else it }
                return branchesAnswer?.takeIf { "for-each-ref" in words } ?: when (words.first()) {
                    "gh" -> gitHubAnswer ?: answer(words, command.input)
                    "node" -> review(command).also { reviewed += words[6] }
                    else -> git.repository.runner.run(command.copy(words = words))
                }
            }
        }

    init {
        git.prepare()
    }

    private fun answer(words: List<String>, input: String): Outcome {
        val path = words[2]
        return when {
            path == "list" -> {
                val branch = words[words.indexOf("--head") + 1]
                Outcome(0, pulls.values.filter { "\"$branch\"" in it }.joinToString(",", "[", "]"))
            }
            path == "graphql" -> Outcome(0, pages.getValue(words.last { it.startsWith("pr=") }.drop(3).toInt()))
            path == "view" -> {
                val number = words[3].toInt()
                val own = comments[number].orEmpty().mapIndexed { at, body -> own(body, "c-${number * 1000 + at}") }
                Outcome(0, """{"comments":[${own.joinToString(",")}]}""")
            }
            "PATCH" in words -> {
                val id = path.substringAfterLast('/').toInt()
                comments.getValue(id / 1000)[id % 1000] = input
                Outcome(0)
            }
            else -> {
                comments.getOrPut(path.removeSuffix("/comments").substringAfterLast('/').toInt(), ::mutableListOf) +=
                    input
                Outcome(0)
            }
        }
    }

    fun openPullRequest(
        vararg fields: Pair<String, String>,
        number: Int = 7,
        state: String = "OPEN",
        fork: Boolean = false,
        branch: String = BRANCH,
    ) {
        pulls[number] =
            """{"number":$number,"title":"The title","state":"$state","headRefName":"$branch",""" +
            """"headRefOid":"$HEAD","isDraft":true,"isCrossRepository":$fork}"""
        pages[number] = page(*fields)
    }

    fun record(vararg records: StateRecord, number: Int = 7) {
        comments.getOrPut(number, ::mutableListOf) += commentsOf(records.toList())
    }

    fun recorded(number: Int = 7): TicketState =
        comments[number].orEmpty().fold(TicketState()) { state, body -> state + OwnComment("", body) }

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
        val hook = PrePush(runner, environment, git.folder, PrintStream(errors))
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
