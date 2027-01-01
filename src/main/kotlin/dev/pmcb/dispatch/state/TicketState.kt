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
    val pushedBranches: Set<String> = emptySet(),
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

    fun wasSent(event: String): Boolean = events.any { it.id == event && it.isSent }

    fun reviewCount(ofCi: Map<Int, Long>): Long {
        val past = lastOfCi(pastReviews)
        val current = lastOfCi(reviews)
        val sinceReset =
            (current.keys + ofCi.keys).sumOf { pull ->
                val before = past[pull] ?: 0
                maxOf(ofCi[pull] ?: 0, current[pull] ?: 0, before) - before
            }
        return reviews.count { it.ci == null } + sinceReset
    }

    private fun lastOfCi(reviews: List<Review>): Map<Int, Long> =
        reviews.mapNotNull { it.ci }.groupBy { it.pullRequest }
            .mapValues { (_, numbers) -> numbers.maxOf { it.number.toLong() } }

    @Suppress("CyclomaticComplexMethod") // -- each kind of record has one line
    operator fun plus(record: StateRecord): TicketState =
        when (record) {
            is Review -> withReview(record)
            is ReviewReset -> copy(reviews = emptyList(), pastReviews = pastReviews + reviews)
            is ReviewStart -> copy(reviewStart = record)
            is PushedBranch -> copy(pushedBranches = pushedBranches + record.branch)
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
