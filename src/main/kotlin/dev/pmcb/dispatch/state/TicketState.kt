package dev.pmcb.dispatch.state

import dev.pmcb.dispatch.OwnComment
import dev.pmcb.dispatch.github.RECORD_HEADER
import kotlinx.serialization.json.Json

private const val COMMENT_LIMIT = 65_000
private const val FENCE = "```"
private val json =
    Json {
        classDiscriminator = "kind"
        ignoreUnknownKeys = true
    }

internal data class TicketState(
    val reviews: List<Review> = emptyList(),
    val pastReviews: List<Review> = emptyList(),
    val reviewStart: ReviewStart? = null,
    val rounds: List<Round> = emptyList(),
    val queuedRound: Round? = null,
    val resumes: Resumes? = null,
    val attempt: Attempt? = null,
    val lastPark: Parked? = null,
    val unpark: Unparked? = null,
    val queuedUnpark: Unparked? = null,
    val newInput: String? = null,
    val finishedBlockers: Set<String> = emptySet(),
    val hold: Hold? = null,
    val reported: Reported? = null,
    val readyMark: ReadyMark? = null,
    val events: List<SentEvent> = emptyList(),
    val damaged: List<String> = emptyList(),
    val sinceDamage: Set<StateRecord> = emptySet(),
) {
    val parked: Parked? get() = lastPark.takeIf { unpark == null }
    val isHeld: Boolean get() = hold?.isHeld == true

    fun withoutQueuedRound(): TicketState = copy(rounds = rounds.filterNot { it == queuedRound })

    fun hadRound(kind: RoundKind, head: String): Boolean =
        rounds.any { it.of == kind && it.head == head && !it.isForCommentsOnly }

    fun wasSent(event: String): Boolean = events.any { it.id == event && it.isSent }

    operator fun plus(record: StateRecord): TicketState =
        when (record) {
            is Review -> withReview(record)
            is ReviewMark -> withMark(record)
            is Round ->
                copy(
                    rounds = withoutQueuedRound().rounds.with(record) { it.of to it.number },
                    queuedRound = record.takeIf { attempt != null },
                )
            is Resumes -> copy(resumes = record)
            is Attempt -> copy(attempt = record, queuedRound = null, queuedUnpark = null)
            is Parked ->
                withoutQueuedRound()
                    .copy(queuedRound = null, lastPark = record, unpark = null, queuedUnpark = null, newInput = null)
            is Unparked -> withUnpark(record)
            is Hold -> copy(hold = record)
            is CleanedUp -> cleanedUp()
            is PullRequestMark -> withMark(record)
            is SentEvent -> copy(events = events.with(record) { it.id })
        }.copy(sinceDamage = sinceDamage + record)

    fun cleanedUp(): TicketState =
        TicketState(
            hold = hold,
            events = events.filter { it.isSent || "-ready-" !in it.id },
            damaged = damaged,
            sinceDamage = sinceDamage,
        )

    private fun withMark(mark: ReviewMark): TicketState =
        when (mark) {
            is ReviewStart -> copy(reviewStart = mark)
            is ReviewReset -> copy(reviews = emptyList(), pastReviews = pastReviews + reviews)
        }

    private fun withMark(mark: PullRequestMark): TicketState =
        when (mark) {
            is Reported -> copy(reported = mark, newInput = null)
            is ReadyMark -> copy(readyMark = mark)
        }

    private fun withUnpark(record: Unparked): TicketState =
        copy(
            unpark = record,
            queuedUnpark = record,
            newInput = lastPark?.let { newInputOf(it, record.input) },
            finishedBlockers = finishedBlockers + record.finished,
        )

    private fun withReview(review: Review): TicketState {
        val isPast = review.ci != null && pastReviews.any { it.ci == review.ci }
        return if (isPast) this else copy(reviews = reviews.with(review) { it.id })
    }

    operator fun plus(comment: OwnComment): TicketState {
        if (!comment.body.startsWith(RECORD_HEADER)) return this
        val lines = comment.body.removePrefix(RECORD_HEADER).lines()
        val records = lines.filterNot { it.isBlank() || it.startsWith(FENCE) }.map(::recordOf)
        val after = records.filterNotNull().fold(this, TicketState::plus)
        val isIntact = records.isNotEmpty() && null !in records
        return if (isIntact) after else after.copy(damaged = after.damaged + comment.url, sinceDamage = emptySet())
    }
}

private fun newInputOf(park: Parked, input: ParkInput): String =
    "This ticket was parked: ${park.why}. Since then there is a new input: ${input.name.lowercase()}."

internal fun commentsOf(records: List<StateRecord>, first: String? = null): List<String> =
    records.fold(listOfNotNull(first)) { bodies, record ->
        val block = "\n\n${FENCE}json\n${record.toLine()}\n$FENCE"
        val longer = (bodies.lastOrNull() ?: RECORD_HEADER) + block
        if (longer.length > COMMENT_LIMIT) bodies + "$RECORD_HEADER$block" else bodies.dropLast(1) + longer
    }

internal fun StateRecord.toLine(): String = json.encodeToString<StateRecord>(this)

@Suppress("CaughtExceptionLogging") // -- the state names the damaged comment
internal fun recordOf(line: String): StateRecord? =
    try {
        json.decodeFromString<StateRecord>(line)
    } catch (_: IllegalArgumentException) {
        null
    }

private fun <T> List<T>.with(newest: T, id: (T) -> Any): List<T> =
    if (none { id(it) == id(newest) }) this + newest else map { if (id(it) == id(newest)) newest else it }
