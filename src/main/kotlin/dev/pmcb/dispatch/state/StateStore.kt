package dev.pmcb.dispatch.state

import dev.pmcb.dispatch.Linear
import dev.pmcb.dispatch.LinearAnswer
import dev.pmcb.dispatch.OwnComment
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.CheckResult
import dev.pmcb.dispatch.github.GitHubReader
import dev.pmcb.dispatch.github.GitHubWriter
import dev.pmcb.dispatch.github.PullRequest

private const val STATUS_LIMIT = 140
private val gap = Regex("""[\s\p{Cc}]+""")

internal class StateStore(
    private val reader: GitHubReader,
    private val writer: GitHubWriter,
    private val linear: Linear,
) {
    fun read(ticket: String, pullRequests: List<Int>): Answer<TicketState> {
        val answers = listOf(linear.ownComments(ticket).toAnswer()) + pullRequests.sorted().map(reader::ownComments)
        val comments = answers.filterIsInstance<Answer.Known<List<OwnComment>>>().flatMap { it.value }
        return answers.firstNotNullOfOrNull { it as? Answer.Missing }
            ?: Answer.Known(comments.fold(TicketState(), TicketState::plus))
    }

    fun write(
        state: TicketState,
        ticket: String,
        pullRequests: List<Int>,
        records: List<StateRecord>,
    ): Answer<TicketState> {
        val news = mutableListOf<StateRecord>()
        val after =
            records.mapNotNull { recordOf(it.toLine()) }.fold(state) { known, record ->
                (known + record).also { if (it != known) news += record }
            }
        if (news.isEmpty()) return Answer.Known(state)
        val body = commentOf(news)
        val newest = pullRequests.maxOrNull()
        val posted =
            if (newest == null) linear.comment(ticket, body).toAnswer() else writer.comment(newest, body)
        return if (posted is Answer.Missing) posted else Answer.Known(after)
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

private val Parked.note: String
    get() {
        val text = if (detail.isBlank()) rule else "$rule: $detail"
        return publicText(text.replace(gap, " "), STATUS_LIMIT).trim()
    }

private fun <T> LinearAnswer<T>.toAnswer(): Answer<T> =
    when (this) {
        is LinearAnswer.Received -> Answer.Known(value)
        is LinearAnswer.Missing -> Answer.Missing(reason ?: "Linear gave no answer")
    }
