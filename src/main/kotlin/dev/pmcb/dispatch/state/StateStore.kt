package dev.pmcb.dispatch.state

import dev.pmcb.dispatch.Linear
import dev.pmcb.dispatch.LinearAnswer
import dev.pmcb.dispatch.OwnComment
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.CheckResult
import dev.pmcb.dispatch.github.GitHubReader
import dev.pmcb.dispatch.github.GitHubWriter
import dev.pmcb.dispatch.github.PullRequest
import dev.pmcb.dispatch.github.RECORD_HEADER
import dev.pmcb.dispatch.github.flatMap
import dev.pmcb.dispatch.github.map
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Path

private const val STATUS_LIMIT = 140
private val gap = Regex("""[\s\p{Cc}]+""")

internal class StateStore(
    private val reader: GitHubReader,
    private val writer: GitHubWriter,
    private val linear: Linear,
    private val lock: Path,
) {
    fun read(ticket: String, pulls: List<Int>): Answer<TicketState> {
        val answers = listOf(linear.ownComments(ticket).toAnswer()) + pulls.sorted().map(reader::ownComments)
        val comments = answers.filterIsInstance<Answer.Known<List<OwnComment>>>().flatMap { it.value }
        return answers.firstNotNullOfOrNull { it as? Answer.Missing }
            ?: Answer.Known(comments.fold(TicketState(), TicketState::plus))
    }

    fun reviewsOf(ticket: String, isRecording: Boolean): Answer<ReviewHistory> =
        unmergedPullsOf(ticket).flatMap { pulls ->
            if (isRecording) return@flatMap recordReviews(ticket, pulls)
            read(ticket, pulls).flatMap { state ->
                reader.newReviews(pulls, state).map { it.fold(state, TicketState::plus) }
            }
        }.map(::ReviewHistory)

    fun write(ticket: String, pulls: List<Int>, records: List<StateRecord>): Answer<TicketState> {
        val before = records.takeWhile { it !is ReviewReset && it !is CleanedUp }
        val end = records.getOrNull(before.size)
        if (end != null && !linear.hasKey) return Answer.Missing("a reset or a cleanup needs LINEAR_API_KEY")
        val (reviews, others) = before.partition { it is Review }
        if (reviews.isNotEmpty()) {
            return unmergedPullsOf(ticket).flatMap { change(ticket, it) { Answer.Known(reviews) } }
                .flatMap { write(ticket, pulls, others + records.drop(before.size)) }
        }
        if (end == null) return change(ticket, pulls) { Answer.Known(records) }
        return write(ticket, pulls, before)
            .flatMap { endReviews(ticket, end) }
            .flatMap { change(ticket, pulls) { Answer.Known(listOfNotNull(end as? CleanedUp)) } }
            .flatMap { write(ticket, pulls, records.drop(before.size + 1)) }
    }

    private fun endReviews(ticket: String, end: StateRecord): Answer<Unit> =
        unmergedPullsOf(ticket).flatMap { pulls ->
            recordReviews(ticket, pulls).flatMap { state ->
                (listOf(null) + pulls.sorted()).firstNotNullOfOrNull { pull ->
                    val last = pull?.let(state::lastOfCi)
                    change(ticket, listOfNotNull(pull)) { before ->
                        val hasNone = last !in state.reviews && before.reviews.isEmpty() && before.damaged.isEmpty()
                        Answer.Known(if (hasNone) emptyList() else listOfNotNull(last) + end)
                    } as? Answer.Missing
                } ?: Answer.Known(Unit)
            }
        }

    fun unmergedPullsOf(ticket: String): Answer<List<Int>> = reader.unmergedPullsOf(ticket)

    private fun recordReviews(ticket: String, pulls: List<Int>): Answer<TicketState> =
        change(ticket, pulls) { before -> reader.newReviews(pulls, before) }

    @Suppress("CaughtExceptionLogging") // -- the caller logs the reason
    private fun change(ticket: String, pulls: List<Int>, recordsAfter: (TicketState) -> Answer<List<StateRecord>>) =
        try {
            synchronized(StateStore::class.java) {
                RandomAccessFile(lock.toFile(), "rw").use { file ->
                    file.channel.lock()
                    read(ticket, pulls).flatMap { old -> recordsAfter(old).flatMap { add(ticket, pulls, old, it) } }
                }
            }
        } catch (error: IOException) {
            Answer.Missing("cannot write the records: $error")
        }

    private fun add(
        ticket: String,
        pulls: List<Int>,
        before: TicketState,
        records: List<StateRecord>,
    ): Answer<TicketState> {
        val news = mutableListOf<StateRecord>()
        val after =
            records.mapNotNull { recordOf(it.toLine()) }.fold(before) { known, record ->
                (known + record).also { if (it != known) news += record }
            }
        val newest = pulls.maxOrNull()
        val own = (newest?.let(reader::ownComments) as? Answer.Known)?.value.orEmpty()
        val written = own.lastOrNull { it.body.startsWith(RECORD_HEADER) }
        val last = written?.takeIf { (TicketState() + it).damaged.isEmpty() }
        val refusal =
            commentsOf(news, last?.body).withIndex().firstNotNullOfOrNull { (index, body) ->
                when {
                    newest == null -> linear.comment(ticket, body).toAnswer()
                    last == null || index > 0 -> writer.comment(newest, body)
                    body == last.body -> null
                    else -> writer.edit(last, body)
                } as? Answer.Missing
            }
        return refusal ?: Answer.Known(after)
    }

    fun show(pull: PullRequest, state: TicketState): Answer<Unit> {
        val shown = pull.checks.ownStatus
        val isFailure = shown?.result == CheckResult.FAILED
        val note = state.parked?.note
        return when {
            note == null && isFailure -> writer.setOwnStatus(pull.head, isFailure = false, "not parked")
            note == null || (isFailure && shown.description == note) -> Answer.Known(Unit)
            else -> writer.setOwnStatus(pull.head, isFailure = true, note)
        }
    }
}

internal val Parked.note: String
    get() {
        val text = if (detail.isBlank()) rule else "$rule: $detail"
        return publicText(text.replace(gap, " "), STATUS_LIMIT).trim()
    }

private fun <T> LinearAnswer<T>.toAnswer(): Answer<T> =
    when (this) {
        is LinearAnswer.Received -> Answer.Known(value)
        is LinearAnswer.Missing -> Answer.Missing(reason ?: "Linear gave no answer")
    }
