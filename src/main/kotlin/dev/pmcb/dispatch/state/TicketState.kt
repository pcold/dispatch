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
    val rounds: List<Round> = emptyList(),
    val resumes: Resumes? = null,
    val attempt: Attempt? = null,
    val lastPark: Parked? = null,
    val unpark: Unparked? = null,
    val hold: Hold? = null,
    val readyMark: ReadyMark? = null,
    val events: List<SentEvent> = emptyList(),
    val damaged: List<String> = emptyList(),
    val sinceDamage: Set<StateRecord> = emptySet(),
) {
    val parked: Parked? get() = lastPark.takeIf { unpark == null }
    val isHeld: Boolean get() = hold?.isHeld == true

    fun hadRound(kind: RoundKind, head: String): Boolean =
        rounds.any { it.of == kind && it.head == head && !it.isForCommentsOnly }

    val history: List<Review>
        get() {
            val index = reviews.withIndex().associate { (place, review) -> review.id to place }
            val order = compareBy<Review>({ index[it.head] ?: index[it.id] }, { it.ci?.pullRequest }, { it.ci?.number })
            return reviews.sortedWith(order)
        }

    val reviewCount: Long
        get() = reviews.count { it.ci == null } + lastNumbers(pastReviews + reviews) - lastNumbers(pastReviews)

    val earlierDefects: List<String> get() = history.map { it.text }.filter { it.isNotEmpty() }

    fun localReviewOf(head: String): Review? = (pastReviews + history).lastOrNull { it.ci == null && it.head == head }

    fun lastOfCi(pull: Int, among: List<Review> = pastReviews + reviews): Review? =
        among.filter { it.ci?.pullRequest == pull }.maxByOrNull { it.ci?.number ?: 0L }

    fun wasSent(event: String): Boolean = events.any { it.id == event && it.isSent }

    operator fun plus(record: StateRecord): TicketState =
        when (record) {
            is Review -> withReview(record)
            is ReviewReset -> copy(reviews = emptyList(), pastReviews = pastReviews + reviews)
            is Round -> copy(rounds = rounds.with(record) { it.of to it.number })
            is Resumes -> copy(resumes = record)
            is Attempt -> copy(attempt = record)
            is Parked -> copy(lastPark = record, unpark = null)
            is Unparked -> copy(unpark = record)
            is Hold -> copy(hold = record)
            is ReadyMark -> copy(readyMark = record)
            is SentEvent -> copy(events = events.with(record) { it.id })
        }.copy(sinceDamage = sinceDamage + record)

    private fun withReview(review: Review): TicketState {
        val last = review.ci?.let { lastOfCi(it.pullRequest, pastReviews)?.ci?.number }
        return if (last != null && review.ci.number <= last) this else copy(reviews = reviews.with(review) { it.id })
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

private fun lastNumbers(reviews: List<Review>): Long =
    reviews.mapNotNull { it.ci }.groupBy { it.pullRequest }.values.sumOf { all -> all.maxOf { it.number } }

private fun <T> List<T>.with(newest: T, id: (T) -> Any): List<T> =
    if (none { id(it) == id(newest) }) this + newest else map { if (id(it) == id(newest)) newest else it }
