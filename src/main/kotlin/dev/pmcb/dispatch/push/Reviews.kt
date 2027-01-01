package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.Linear
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.Findings
import dev.pmcb.dispatch.github.GitHubReader
import dev.pmcb.dispatch.github.GitHubWriter
import dev.pmcb.dispatch.github.PullRequestState
import dev.pmcb.dispatch.github.defectsOf
import dev.pmcb.dispatch.http.SystemHttpTransport
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.refuse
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
    runner: ProcessRunner,
    settings: Settings,
    private val guard: Path,
    private val branch: String,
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
    private val pulls by lazy { known(reader.allOf(branch)).filter { it.state != PullRequestState.MERGED } }
    private val listed by lazy { pulls.find { it.state == PullRequestState.OPEN } }
    private val open by lazy { listed?.let { known(reader.pullRequest(it.number)) } }

    val description: String get() = open?.let { "${listed?.title}\n${it.description}\n" }.orEmpty()

    fun add(vararg news: StateRecord): TicketState {
        val state =
            FileChannel.open(waiting, CREATE, READ, WRITE).use { file ->
                file.lock()
                val lines = Channels.newInputStream(file).readBytes().decodeToString().lines()
                val own = news.map { it.toLine() }
                file.write(ByteBuffer.wrap(own.joinToString("") { "$it\n" }.toByteArray()))
                val records = (lines.filter { it.isNotEmpty() } + own).map { recordOf(it) ?: refuseDamaged("$waiting") }
                if (pulls.isEmpty()) {
                    records.fold(TicketState(), TicketState::plus)
                } else {
                    known(store.write(guard.name, pulls.map { it.number }, records)).also { file.truncate(0) }
                }
            }
        state.damaged.firstOrNull()?.let(::refuseDamaged)
        return state
    }

    fun requireRoom(state: TicketState) {
        val ofCi = open?.let { Findings(it, emptyList(), defersNits = false).reviews } ?: 0
        if (state.reviewCount(listed?.number, ofCi) < cap) return
        val found = if ((state.reviews.lastOrNull()?.defects ?: 0) > 0) ", and the last one found a DEFECT" else ""
        val why = "all $cap reviews are used (REVIEW_CAP)$found"
        guard.resolve("refused").writeText("$why\n")
        refuse("refused to push, because $why. $STOP")
    }

    fun earlierDefects(state: TicketState): List<String> =
        state.reviews.filter { it.defects > 0 && (it.ci == null || it.ci.pullRequest != listed?.number) }
            .map { it.text } + open?.let(::defectsOf).orEmpty().map { "- $it" }

    private fun refuseDamaged(place: String): Nothing =
        refuse("refused to push, because the record of the reviews is damaged: $place. $STOP")

    private fun <T> known(answer: Answer<T>): T =
        when (answer) {
            is Answer.Known -> answer.value
            is Answer.Missing -> {
                errors.println(answer.reason)
                refuse("refused to push $branch: could not read the reviews of its pull request. Push again.")
            }
        }
}
