package dev.pmcb.dispatch.state

internal class ReviewHistory(state: TicketState) {
    val reviews: List<Review> = inOrder(state.reviews)
    val count: Long get() = countOf(reviews)
    val lastDefect: String get() = if (now > 0) ", and the last one found a DEFECT" else ""
    val damage: String? =
        "the record of its reviews is damaged: ${state.damaged.joinToString()}"
            .takeIf { state.damaged.isNotEmpty() && state.sinceDamage.filterIsInstance<ReviewReset>().isEmpty() }
    val lackOfProgress: String?
        get() =
            when {
                now > 0 && isRepeated ->
                    "a DEFECT that was already reported is back${placesOf(last.found.filter { it.isRepeated })}"
                now > 0 && prior in 1..now && !isSameForCi ->
                    "the DEFECT count did not drop, from $prior to $now${placesOf(last.found)}"
                else -> null
            }

    private val pastNumbers = numbersIn(state.pastReviews)
    private val last: Review get() = reviews.last()
    private val earlier = reviews.dropLast(1)
    private val now = reviews.lastOrNull()?.defects ?: 0
    private val prior = earlier.lastOrNull()?.defects ?: 0
    private val isRepeated: Boolean
        get() = last.isRepeated && (last.ci != null || earlier.any { it.defects > 0 })

    private val isSameForCi: Boolean
        get() = last.ci != null && earlier.any { it.ci == null && it.head == last.head && it.defects > 0 }

    fun hasExtraRoundAt(cap: Long): Boolean {
        val sinceCap = reviews.filterIndexed { index, _ -> countOf(reviews.take(index + 1)) >= cap }
        val knowsAll = count - cap < sinceCap.size
        return knowsAll && sinceCap.all { it.head == last.head } && sinceCap.count { it.ci != null } <= 1
    }

    private fun countOf(some: List<Review>): Long =
        some.count { it.ci == null } +
            numbersIn(some).entries.sumOf { (pull, number) -> number - (pastNumbers[pull] ?: 0) }
}

private fun inOrder(reviews: List<Review>): List<Review> {
    val (ofCi, local) = reviews.partition { it.ci != null }
    val reviewedHere = local.map { it.head }.toSet()
    return reviews.flatMap { review ->
        when {
            review.ci == null -> listOf(review) + ofCi.filter { it.head == review.head }.sortedWith(byNumber)
            review.head in reviewedHere -> emptyList()
            else -> listOf(review)
        }
    }
}

private val byNumber = compareBy<Review>({ it.ci?.pullRequest }, { it.ci?.number })

private fun numbersIn(reviews: List<Review>): Map<Int, Long> =
    reviews.mapNotNull { it.ci }.groupBy { it.pullRequest }.mapValues { (_, all) -> all.maxOf { it.number } }

private fun placesOf(found: List<Defect>): String =
    found.mapNotNull { it.place }.joinToString().let { if (it.isEmpty()) "" else ": $it" }
