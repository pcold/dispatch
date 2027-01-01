package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.Linear
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.git.Git
import dev.pmcb.dispatch.git.keyOf
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.Findings
import dev.pmcb.dispatch.github.GitHubReader
import dev.pmcb.dispatch.github.GitHubWriter
import dev.pmcb.dispatch.github.PullRequestState
import dev.pmcb.dispatch.github.defectsOf
import dev.pmcb.dispatch.http.SystemHttpTransport
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.refuse
import dev.pmcb.dispatch.state.PushedBranch
import dev.pmcb.dispatch.state.StateRecord
import dev.pmcb.dispatch.state.StateStore
import dev.pmcb.dispatch.state.TicketState
import dev.pmcb.dispatch.state.recordOf
import dev.pmcb.dispatch.state.toLine
import java.io.PrintStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import kotlin.io.path.name
import kotlin.io.path.writeText

private const val STOP = "End with DISPATCH_RESULT: parked review-cap"

internal class Reviews(
    private val runner: ProcessRunner,
    settings: Settings,
    private val guard: Path,
    directory: Path,
    private val remote: String,
    private val pushed: List<String>,
    private val errors: PrintStream,
) {
    private val cap = settings[Setting.REVIEW_CAP]
    private val reader = GitHubReader(runner, settings)
    private val store =
        StateStore(
            reader,
            GitHubWriter(runner, settings),
            Linear(SystemHttpTransport(), key = null) {},
            guard.resolveSibling("records.lock"),
        )
    private val waiting = guard.resolve("reviews")
    private val ownBranches by lazy {
        val all = Git(runner, directory).attempt("for-each-ref", "--format=%(refname:lstrip=2)", "refs/heads")
        if (!all.succeeded) refuse("refused to push to $remote: git listed no branches: ${all.errors.trim()}")
        val own = all.output.lines().filter { it.contains("/${keyOf(guard.name)}-", ignoreCase = true) }
        own.ifEmpty { refuse("refused to push to $remote: the clone has no branch of ${guard.name}") }.toSet()
    }
    private val ofTicket by lazy { pullsOf(ownBranches) }
    private val contents by lazy {
        (ofTicket + pullsOf(add().pushedBranches)).distinct().associateWith { known(reader.pullRequest(it)) }
    }

    fun read(): TicketState = add((pushed - ownBranches).map { PushedBranch(head = null, branch = it) })

    fun descriptionOf(branch: String): String {
        val open = known(reader.currentOf(branch))?.takeIf { it.state == PullRequestState.OPEN } ?: return ""
        return "${open.title}\n${contents.getValue(open.number).description}\n"
    }

    private fun pullsOf(branches: Set<String>): List<Int> =
        branches.flatMap { known(reader.allOf(it)) }.filter { it.state != PullRequestState.MERGED }.map { it.number }

    fun add(news: List<StateRecord> = emptyList()): TicketState {
        val state =
            FileChannel.open(waiting, CREATE, READ, WRITE).use { file ->
                file.lock()
                val lines = Channels.newInputStream(file).readBytes().decodeToString().lines()
                val own = news.map { it.toLine() }
                file.write(ByteBuffer.wrap(own.joinToString("") { "$it\n" }.toByteArray()))
                val records = (lines.filter { it.isNotEmpty() } + own).map { recordOf(it) ?: refuseDamaged("$waiting") }
                if (ofTicket.isEmpty()) {
                    records.fold(TicketState(), TicketState::plus)
                } else {
                    known(store.write(guard.name, ofTicket, records)).also { file.truncate(0) }
                }
            }
        state.damaged.firstOrNull()?.let(::refuseDamaged)
        return state
    }

    fun requireRoom(state: TicketState) {
        val ofCi = contents.mapValues { (_, pull) -> Findings(pull, emptyList(), defersNits = false).reviews }
        if (state.reviewCount(ofCi) < cap) return
        val found = if ((state.reviews.lastOrNull()?.defects ?: 0) > 0) ", and the last one found a DEFECT" else ""
        val why = "all $cap reviews are used (REVIEW_CAP)$found"
        guard.resolve("refused").writeText("$why\n")
        refuse("refused to push, because $why. $STOP")
    }

    fun earlierDefects(state: TicketState): List<String> =
        state.reviews.filter { it.defects > 0 && it.ci == null }.map { it.text } +
            contents.values.flatMap(::defectsOf).map { "- $it" }

    private fun refuseDamaged(place: String): Nothing =
        refuse("refused to push, because the record of the reviews is damaged: $place. $STOP")

    private fun <T> known(answer: Answer<T>): T =
        when (answer) {
            is Answer.Known -> answer.value
            is Answer.Missing -> {
                errors.println(answer.reason)
                refuse("refused to push to $remote: could not read the reviews of its pull request. Push again.")
            }
        }
}
