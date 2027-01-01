package dev.pmcb.dispatch.command

import dev.pmcb.dispatch.Cli
import dev.pmcb.dispatch.Console
import dev.pmcb.dispatch.FakeLinear
import dev.pmcb.dispatch.Linear
import dev.pmcb.dispatch.OwnComment
import dev.pmcb.dispatch.Run
import dev.pmcb.dispatch.Secret
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.TestClock
import dev.pmcb.dispatch.git.BRANCH
import dev.pmcb.dispatch.git.GitSandbox
import dev.pmcb.dispatch.github.GitHubReader
import dev.pmcb.dispatch.github.GitHubWriter
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.OWN_STATUS
import dev.pmcb.dispatch.github.RECORD_HEADER
import dev.pmcb.dispatch.github.checks
import dev.pmcb.dispatch.github.json
import dev.pmcb.dispatch.github.listPage
import dev.pmcb.dispatch.github.own
import dev.pmcb.dispatch.github.page
import dev.pmcb.dispatch.github.review
import dev.pmcb.dispatch.github.status
import dev.pmcb.dispatch.observed.SessionRecords
import dev.pmcb.dispatch.observed.processesIn
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.push.PrePush
import dev.pmcb.dispatch.push.Push
import dev.pmcb.dispatch.push.line
import dev.pmcb.dispatch.state.StateRecord
import dev.pmcb.dispatch.state.StateStore
import dev.pmcb.dispatch.state.TicketState
import dev.pmcb.dispatch.state.commentOf
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.createParentDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal const val UNREADABLE = "$RECORD_HEADER\n\n```json\n{\"kind\":\n```"

internal data class Result(val exitCode: Int, val output: List<String>, val errors: String)

internal data class FakePull(
    val number: Int = 7,
    val branch: String = BRANCH,
    val state: String = "OPEN",
    val isDraft: Boolean = false,
    val isFork: Boolean = false,
    val isInSearch: Boolean = true,
    val ownStatus: String? = null,
    val title: String = "x",
) {
    fun listed() =
        """{"number":$number,"title":${json(title)},"state":"$state","headRefName":"$branch","baseRefName":"main",""" +
            """"headRefOid":"$HEAD","isDraft":$isDraft,"isCrossRepository":$isFork}"""
}

internal class CommandSandbox : AutoCloseable {
    val git = GitSandbox()
    val home: Path = git.root.resolve("d").createDirectories()
    val linear = FakeLinear()
    val environment = mutableMapOf("HOME" to "${git.root}/home", "LINEAR_API_KEY" to "lin_secret")
    val pulls = mutableListOf<FakePull>()
    val comments = mutableMapOf<Int, MutableList<String>>()
    val statuses = mutableListOf<String>()
    var refusedCall: (List<String>) -> Boolean = { false }
    val errors = ByteArrayOutputStream()
    val machineFile: Path = git.root.resolve("machine.sh")
    val worktree: Path = git.folder
    private val processes = processesIn(git.root.resolve("proc"))
    private val runner =
        object : ProcessRunner {
            override fun run(command: Command): Outcome =
                when {
                    command.words.first() != "gh" -> git.runner.run(command)
                    refusedCall(command.words) -> Outcome(1, errors = "HTTP 502\n")
                    else -> Outcome(0, gitHub(command.words.drop(1), command.input))
                }
        }
    val sessions = SessionRecords(Settings(mapOf(Setting.DISPATCH_HOME to "$home")), processes)
    val log: String get() = home.resolve("dispatch.log").takeIf { it.exists() }?.readText().orEmpty()

    init {
        val prompt = git.root.resolve("prompt.md").also { it.writeText("Do @@TICKET@@\n") }
        machineFile.writeText(
            "REPO_DIR=\"${git.repository.folder}\"\nDISPATCH_HOME=\"$home\"\nWORKTREE_ROOT=\"${git.root}/wt\"\n",
        )
        git.commitToMain(
            ".dispatch/config.sh",
            "LINEAR_TEAM=ABC\nGH_REPO=example-owner/example-repo\nPROMPT_FILE=\"$prompt\"\nLOCAL_REVIEW=\nGATES=x\n",
        )
        ticket("ABC-1", git.ticket.text.orEmpty())
    }

    fun ticket(id: String, text: String) = write("tickets/$id.md", text)

    fun write(file: String, text: String) = home.resolve(file).createParentDirectories().writeText(text)

    fun queue(vararg lines: String) = write("queue.txt", lines.joinToString("") { "$it\n" })

    fun recorded(vararg records: StateRecord, pull: Int = 7) {
        comments.getOrPut(pull, ::mutableListOf) += commentOf(records.toList())
    }

    fun stateOf(pull: Int = 7): TicketState = foldOf(comments[pull].orEmpty())

    fun stateOnIssue(): TicketState = foldOf(linear.comments.map { it.body })

    private fun foldOf(bodies: List<String>) =
        bodies.fold(TicketState()) { state, body -> state + OwnComment("x", body) }

    fun dispatch(vararg arguments: String): Result {
        errors.reset()
        val output = ByteArrayOutputStream()
        val console = Console(PrintStream(output), PrintStream(errors))
        val clock = TestClock(Instant.parse("2026-01-02T03:04:05.678Z"))
        val exitCode =
            Cli(runner, clock, environment, console, linear, processes)
                .run(listOf("$machineFile") + arguments)
        return Result(exitCode, "$output".lines().dropLast(1), "$errors")
    }

    fun push(head: String, cap: Int): Run {
        val guard = home.resolve("push-guard/ABC-1").createDirectories()
        val variables =
            mapOf(
                "DISPATCH_PUSH_GUARD" to "$guard",
                "DISPATCH_GH_REPO" to "example-owner/example-repo",
                "DISPATCH_BASE_BRANCH" to "main",
                "DISPATCH_REVIEW_CAP" to "$cap",
                "LINEAR_API_KEY" to environment["LINEAR_API_KEY"].orEmpty(),
            )
        val hookErrors = ByteArrayOutputStream()
        val hook = PrePush(runner, variables, git.folder, PrintStream(hookErrors), linear)
        val push = Push("git push", git.root.resolve("no-hook"), "origin", "${git.origin.folder}", "${line(head)}\n")
        return Run(hook.run(push), "$hookErrors")
    }

    fun store(): StateStore {
        val settings =
            Settings(
                mapOf(
                    Setting.GH_REPO to "example-owner/example-repo",
                    Setting.BRANCH_PREFIX to "dispatch",
                ),
            )
        val key = environment["LINEAR_API_KEY"]?.let(::Secret)
        val lock = home.resolve("records.lock")
        return StateStore(GitHubReader(runner, settings), GitHubWriter(runner, settings), Linear(linear, key) {}, lock)
    }

    fun status(): List<String> = dispatch("status").output

    fun statusOf(ticket: String = "ABC-1"): String = status().last { it.startsWith("$ticket ") }

    private fun gitHub(words: List<String>, body: String): String {
        val path = words[1]
        return when {
            path == "list" -> listed(words)
            path == "view" -> {
                val number = words[2].toInt()
                val written =
                    comments[number].orEmpty().mapIndexed { index, text ->
                        val id = "issuecomment-${number * COMMENTS + index}"
                        if (text.startsWith(RECORD_HEADER)) own(text, id) else review(text, id)
                    }
                """{"comments":[${written.joinToString(",")}]}"""
            }
            path == "graphql" && words.none { it.startsWith("pr=") } ->
                listPage(*pulls.filter { it.state != "MERGED" }.map { it.listed() }.toTypedArray())
            path == "graphql" -> pageOf(pulls.first { "pr=${it.number}" in words })
            "/statuses/" in path -> "".also { statuses += words.takeLast(3).joinToString(" ") }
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

    private fun listed(words: List<String>): String {
        val filters = words.zipWithNext().toMap()
        val start = filters["--search"]?.removePrefix("head:")
        val found =
            pulls.filter {
                when {
                    start != null -> it.isInSearch && it.branch.startsWith(start)
                    "--head" in filters -> it.branch == filters["--head"]
                    else -> it.state == "OPEN"
                }
            }
        return found.joinToString(",", "[", "]") { it.listed() }
    }

    private fun pageOf(pull: FakePull): String {
        val own = pull.ownStatus?.let { """{"context":${status(OWN_STATUS, it, "size-limit")}}""" } ?: "null"
        return page(
            "state" to json(pull.state),
            "headRefName" to json(pull.branch),
            "isDraft" to "${pull.isDraft}",
            "commits" to checks().replace("\"oid\"", "\"status\":$own,\"oid\""),
        )
    }

    override fun close() = git.close()
}

private const val COMMENTS = 1000

internal fun commandSandbox(test: CommandSandbox.() -> Unit) = CommandSandbox().use(test)
