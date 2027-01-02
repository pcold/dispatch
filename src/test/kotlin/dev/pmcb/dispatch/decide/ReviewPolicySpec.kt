package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.OwnComment
import dev.pmcb.dispatch.decide.ReviewDecision.Allow
import dev.pmcb.dispatch.decide.ReviewDecision.Park
import dev.pmcb.dispatch.github.CommentAnchor
import dev.pmcb.dispatch.github.known
import dev.pmcb.dispatch.github.nodes
import dev.pmcb.dispatch.github.pullRequest
import dev.pmcb.dispatch.github.review
import dev.pmcb.dispatch.github.summaryId
import dev.pmcb.dispatch.github.thread
import dev.pmcb.dispatch.observed.ObservedPullRequest
import dev.pmcb.dispatch.state.CiNumber
import dev.pmcb.dispatch.state.Defect
import dev.pmcb.dispatch.state.Parked
import dev.pmcb.dispatch.state.Review
import dev.pmcb.dispatch.state.ReviewHistory
import dev.pmcb.dispatch.state.ReviewReset
import dev.pmcb.dispatch.state.StateRecord
import dev.pmcb.dispatch.state.TicketState
import dev.pmcb.dispatch.state.ciReview
import dev.pmcb.dispatch.state.localReview
import dev.pmcb.dispatch.state.newCiReview
import dev.pmcb.dispatch.state.recordComment
import dev.pmcb.dispatch.state.toLine
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

private const val CAP = 5L
private const val ALL_USED = "all 5 reviews are used (REVIEW_CAP)"
private const val USED_WITH_DEFECT = "$ALL_USED, and the last one found a DEFECT"
private const val IS_BACK = "a DEFECT that was already reported is back"
private const val DAMAGED = "the record of its reviews is damaged: https://r/1"
private val goOn = Allow(isExtraRound = false)
private val closed = mapOf("state" to "\"CLOSED\"")
private val movedOn = arrayOf(local('a', 9), local('b', 8), local('c', 7), ci(1, 'c', 6), local('d', 5))
private val extraRound = Allow(isExtraRound = true)

private fun head(name: Char) = "$name".repeat(40)

private fun local(name: Char, defects: Int) = localReview(head(name), defects)

private fun ci(number: Int, name: Char, defects: Int, pullRequest: Int = 7) =
    ciReview(pullRequest, number, head(name), defects)

private fun ciNumber(number: Int) = CiNumber(7, number.toLong(), CommentAnchor(summaryId(7)), number)

private fun newReview(pull: ObservedPullRequest, state: TicketState) =
    newCiReview(pull.number, pull.content, state).known()

private fun TicketState.withNewReviewOf(pull: ObservedPullRequest?) =
    listOfNotNull(pull?.let { newReview(it, this) }).fold(this, TicketState::plus)

private fun afterInput(pull: ObservedPullRequest, parked: TicketState) =
    reviewsAfterInput(pull, parked).fold(parked.withNewReviewOf(pull), TicketState::plus)

private fun decideReviews(state: TicketState, pull: ObservedPullRequest?, cap: Long) =
    decideReviews(ReviewHistory(state.withNewReviewOf(pull)), pull, cap)

private fun stateOf(vararg records: StateRecord) = records.fold(TicketState(), TicketState::plus)

private fun decide(vararg records: StateRecord, pull: ObservedPullRequest? = null, cap: Long = CAP) =
    decideReviews(stateOf(*records), pull, cap)

private fun countsOf(vararg records: StateRecord) =
    ReviewHistory(stateOf(*records)).let { history -> history.reviews.map { it.defects } to history.count.toInt() }

private fun reviewed(
    number: Int,
    name: Char,
    defects: Int,
    comments: List<String> = List(defects) { "discussion_r$number$it" },
    verdict: String? = if (defects > 0) "BLOCK" else "CLEAN",
    marks: String = "x",
    pullRequest: Int = 7,
    fields: Map<String, String> = emptyMap(),
): ObservedPullRequest {
    val lines =
        listOfNotNull(
            "<!-- claude-review -->",
            "<!-- claude-review-head: ${head(name)} x -->",
            "<!-- claude-review-history: $number $defects $marks -->",
            verdict?.let { "**Verdict: $it** at `${head(name).take(7)}`" },
            "- DEFECT: $defects",
        )
    val found =
        mapOf(
            "headRefOid" to "\"${head(name)}\"",
            "reviewThreads" to nodes(*comments.map { thread(review("**DEFECT** No.", it)) }.toTypedArray()),
            "comments" to nodes(review(lines.joinToString("\n"), summaryId(pullRequest))),
        )
    val all = (found + fields).entries.map { it.toPair() }.toTypedArray()
    return ObservedPullRequest(pullRequest, pullRequest(*all))
}

private val fourLocal = arrayOf(local('a', 9), local('b', 8), local('c', 7), local('d', 6))
private val fiveOfCi = Array(5) { ci(it + 1, 'a' + it, 5 - it) }

class ReviewPolicySpec : FunSpec({
    test("a ticket without reviews goes on") {
        decide() shouldBe goOn
        decide(pull = ObservedPullRequest(7, pullRequest())) shouldBe goOn
        decide(ReviewReset(null)) shouldBe goOn
    }

    test("reviews go on while the DEFECT count drops") {
        val histories =
            listOf(
                arrayOf<StateRecord>(local('a', 9)),
                arrayOf(local('a', 3), local('b', 2), local('c', 1), local('d', 0)),
                arrayOf(ci(1, 'a', 3), ci(2, 'b', 2), ci(3, 'c', 1)),
                arrayOf(local('a', 3), ci(1, 'a', 2), local('b', 1)),
            )
        histories.forEach { withClue(it.toList()) { decide(*it) shouldBe goOn } }
    }

    test("a DEFECT count that did not drop parks") {
        decide(local('a', 2), local('b', 2)) shouldBe Park("the DEFECT count did not drop, from 2 to 2")
        decide(ci(1, 'a', 2), ci(2, 'b', 3)) shouldBe Park("the DEFECT count did not drop, from 2 to 3")
        decide(ci(1, 'a', 2), local('b', 2)) shouldBe Park("the DEFECT count did not drop, from 2 to 2")
        decide(local('a', 2), ci(1, 'b', 2)) shouldBe Park("the DEFECT count did not drop, from 2 to 2")
    }

    test("a count after a clean review is no lack of progress") {
        decide(local('a', 1), local('b', 0), local('c', 4)) shouldBe goOn
    }

    test("the review of the CI that repeats the local one of its head is no lack of progress") {
        decide(local('a', 2), ci(1, 'a', 2)) shouldBe goOn
        decide(local('a', 0), ci(1, 'a', 2), ci(2, 'a', 2)) shouldBe
            Park("the DEFECT count did not drop, from 2 to 2")
    }

    test("the reason names the places of the DEFECTs that have one") {
        val last = local('b', 3).copy(found = listOf(Defect("a.sh:5"), Defect(null), Defect("b\u0000\n.sh:7")))
        decide(local('a', 3), last) shouldBe Park("the DEFECT count did not drop, from 3 to 3: a.sh:5, b  .sh:7")
    }

    test("a repeated DEFECT of a local review parks only if an earlier review had one") {
        val found = listOf(Defect("a.sh:5"), Defect("b.sh:7", isRepeated = true), Defect("c.sh:7", isRepeated = true))
        val back = local('c', 1).copy(isRepeated = true, found = found)
        decide(local('a', 3), local('b', 0), back) shouldBe Park("$IS_BACK: b.sh:7, c.sh:7")
        decide(local('a', 0), back) shouldBe goOn
        decide(back) shouldBe goOn
        decide(local('a', 3), back.copy(defects = 0)) shouldBe goOn
    }

    test("a repeated DEFECT of an older review does not park") {
        decide(local('a', 3), local('b', 2).copy(isRepeated = true), local('c', 1)) shouldBe goOn
    }

    test("a repeated DEFECT of the CI parks without the places of its new comments") {
        decide(ci(1, 'a', 3), pull = reviewed(2, 'b', 2, marks = "repeated-defect")) shouldBe Park(IS_BACK)
    }

    test("a DEFECT that still stands without a new comment is back") {
        val first = requireNotNull(newReview(reviewed(1, 'a', 3), TicketState()))
        decide(first, pull = reviewed(2, 'b', 2, listOf("discussion_r10", "discussion_r20"))) shouldBe Park(IS_BACK)
        decide(first, pull = reviewed(2, 'b', 2, listOf("discussion_r10", "discussion_r20", "discussion_r21"))) shouldBe
            goOn
        decide(first, ci(2, 'b', 0), pull = reviewed(3, 'c', 1, listOf("discussion_r10"))) shouldBe Park(IS_BACK)
    }

    test("a DEFECT is still known after its record was written in a repository with a name like a token") {
        val threads = nodes(thread(review("**DEFECT** No.", "discussion_r10").replace("/o/r/", "/o/highs_solver/")))
        val fields = mapOf("reviewThreads" to threads)
        val first = requireNotNull(newReview(reviewed(1, 'a', 2, fields = fields), TicketState()))
        val read = TicketState() + OwnComment("https://r/1", recordComment(first.toLine()))
        read.reviews.single() shouldBe first
        decideReviews(read, reviewed(2, 'b', 1, fields = fields), CAP) shouldBe Park(IS_BACK)
    }

    test("a second review of a head that still has a DEFECT parks") {
        decide(ci(1, 'a', 3), pull = reviewed(2, 'a', 1)) shouldBe Park(IS_BACK)
        decide(ci(1, 'a', 0), pull = reviewed(2, 'a', 1)) shouldBe goOn
    }

    test("the first review of a pull request repeats nothing") {
        newReview(reviewed(1, 'a', 2, comments = emptyList(), marks = "repeated-defect"), TicketState())
            ?.isRepeated shouldBe false
    }

    test("local reviews and those of the CI have one ceiling") {
        decide(*fourLocal) shouldBe goOn
        decide(*fourLocal, local('e', 1)) shouldBe Park(USED_WITH_DEFECT)
        decide(*fourLocal, local('e', 0)) shouldBe Park(ALL_USED)
        decide(*fourLocal, ci(1, 'e', 1)) shouldBe Park(USED_WITH_DEFECT)
        decide(*fiveOfCi) shouldBe Park(USED_WITH_DEFECT)
        decide(local('a', 1), cap = 1) shouldBe
            Park("all 1 reviews are used (REVIEW_CAP), and the last one found a DEFECT")
    }

    test("a review of the CI that nobody has recorded counts") {
        countsOf(ci(4, 'a', 1)) shouldBe (listOf(1) to 4)
        decide(ci(5, 'a', 1)) shouldBe Park(USED_WITH_DEFECT)
        decide(pull = reviewed(5, 'a', 0)) shouldBe Park(ALL_USED)
        decide(*fourLocal, pull = reviewed(1, 'e', 0)) shouldBe Park(ALL_USED)
    }

    test("a review number that is too large does not make the count small") {
        decide(local('a', 0), ci(Int.MAX_VALUE, 'b', 0)) shouldBe Park(ALL_USED)
    }

    test("a pull request with BLOCK gets one extra round at the cap") {
        val atCap =
            mapOf(
                "the CI found it" to decide(*fiveOfCi, pull = reviewed(5, 'e', 1)),
                "the CI found it just now" to decide(*fourLocal, pull = reviewed(1, 'e', 1)),
                "the local review of the head was clean" to
                    decide(*fourLocal, local('e', 0), pull = reviewed(1, 'e', 1)),
                "the local review of the next head found one" to
                    decide(*movedOn, pull = reviewed(1, 'c', 6)),
                "no DEFECT is left" to decide(*fiveOfCi, pull = reviewed(5, 'e', 0, verdict = "BLOCK")),
            )
        atCap.forEach { (case, decision) -> withClue(case) { decision shouldBe extraRound } }
    }

    test("the extra round ends with the next review") {
        decide(*fiveOfCi.dropLast(1).toTypedArray(), ci(5, 'e', 2), pull = reviewed(6, 'f', 1)) shouldBe
            Park(USED_WITH_DEFECT)
        decide(*fourLocal, local('e', 5), local('f', 4), pull = reviewed(1, 'd', 6)) shouldBe Park(USED_WITH_DEFECT)
        decide(*fiveOfCi, pull = reviewed(6, 'e', 0, verdict = "BLOCK")) shouldBe Park(ALL_USED)
        decide(*fiveOfCi, local('f', 0), pull = reviewed(6, 'f', 1)) shouldBe Park(USED_WITH_DEFECT)
    }

    test("a review after the cap that nobody has recorded ends the extra round") {
        decide(*fiveOfCi.take(4).toTypedArray(), pull = reviewed(6, 'f', 1)) shouldBe Park(USED_WITH_DEFECT)
        decide(*fourLocal, pull = reviewed(2, 'e', 1)) shouldBe Park(USED_WITH_DEFECT)
        decide(*fourLocal, local('e', 0), pull = reviewed(2, 'e', 1)) shouldBe Park(USED_WITH_DEFECT)
        val restarted = arrayOf(*fiveOfCi, ReviewReset(null), ci(6, 'a', 3), ci(9, 'b', 2))
        decide(*restarted, pull = reviewed(11, 'c', 1)) shouldBe Park(USED_WITH_DEFECT)
    }

    test("a review before the cap that nobody has recorded keeps the extra round") {
        decide(*fiveOfCi.take(3).toTypedArray(), pull = reviewed(5, 'e', 1)) shouldBe extraRound
        decide(pull = reviewed(5, 'e', 1)) shouldBe extraRound
        decide(*fiveOfCi, ReviewReset(null), ci(6, 'a', 3), pull = reviewed(10, 'c', 1)) shouldBe extraRound
    }

    test("no extra round starts without a BLOCK at the head of the pull request") {
        val other = mapOf("headRefOid" to "\"${head('f')}\"")
        listOf(
            null,
            reviewed(5, 'e', 0),
            reviewed(5, 'e', 1, verdict = null),
            reviewed(5, 'e', 1, fields = other),
            reviewed(5, 'e', 1, fields = closed),
        ).forEach { withClue(it) { decide(*fiveOfCi, pull = it) shouldBe Park(USED_WITH_DEFECT) } }
    }

    test("a lack of progress comes before the extra round") {
        val reviews = fiveOfCi.dropLast(1).toTypedArray()
        decide(*reviews, pull = reviewed(5, 'e', 2)) shouldBe
            Park("the DEFECT count did not drop, from 2 to 2: a.sh:5, a.sh:5")
        decide(*reviews, pull = reviewed(5, 'e', 1, marks = "repeated-defect")) shouldBe Park(IS_BACK)
    }

    test("a review of the CI comes right after the last local one of its head") {
        countsOf(local('a', 0), local('b', 1), ci(1, 'a', 2)) shouldBe (listOf(0, 2, 1) to 3)
        countsOf(ci(1, 'a', 2), local('a', 3), local('b', 1)) shouldBe (listOf(3, 2, 1) to 3)
        countsOf(local('a', 4), local('b', 1), ci(2, 'a', 2), ci(1, 'a', 3)) shouldBe (listOf(4, 3, 2, 1) to 4)
        countsOf(local('a', 4), ci(1, 'a', 2, pullRequest = 8), ci(3, 'a', 3)) shouldBe (listOf(4, 3, 2) to 5)
    }

    test("a review of the CI without a local one of its head keeps its place") {
        countsOf(local('a', 3), ci(1, 'c', 2), local('b', 1)) shouldBe (listOf(3, 2, 1) to 3)
        countsOf(local('a', 3), local('b', 2), ci(1, 'c', 1)) shouldBe (listOf(3, 2, 1) to 3)
    }

    test("a review that is recorded twice counts once") {
        countsOf(local('a', 3), local('a', 3), ci(1, 'a', 2), ci(1, 'a', 2), local('b', 1)) shouldBe
            (listOf(3, 2, 1) to 3)
    }

    test("the reviews of a replacement pull request count from one again and add up") {
        val old = arrayOf(ci(1, 'a', 9), ci(2, 'b', 8), ci(3, 'c', 7))
        val first = requireNotNull(newReview(reviewed(1, 'd', 2, pullRequest = 8), stateOf(*old)))
        countsOf(*old, first) shouldBe (listOf(9, 8, 7, 2) to 4)
        decide(*old, first) shouldBe goOn
        decide(*old, first, pull = reviewed(2, 'e', 2, pullRequest = 8)) shouldBe
            Park("the DEFECT count did not drop, from 2 to 2: a.sh:5, a.sh:5")
    }

    test("the new review of the CI is recorded with its DEFECTs") {
        val known = ci(1, 'a', 2).copy(found = listOf(Defect("a.sh:5", CommentAnchor("discussion_r10"))))
        newReview(reviewed(2, 'b', 1, listOf("discussion_r10", "discussion_r20")), stateOf(known)) shouldBe
            Review(
                head('b'),
                ciNumber(2),
                defects = 1,
                isRepeated = false,
                text = "- a.sh:5: **DEFECT** No.",
                found = listOf(Defect("a.sh:5", CommentAnchor("discussion_r20"))),
            )
    }

    test("a review of the CI is new unless the last one has its head and its number") {
        val state = stateOf(ci(2, 'a', 2))
        newReview(reviewed(3, 'b', 1), state)?.ci shouldBe ciNumber(3)
        newReview(reviewed(3, 'b', 1, verdict = null), state)?.ci shouldBe ciNumber(3)
        newReview(reviewed(2, 'a', 2), state).shouldBeNull()
        newReview(reviewed(2, 'a', 2), state + ReviewReset(null)).shouldBeNull()
        newReview(ObservedPullRequest(7, pullRequest()), state).shouldBeNull()
    }

    test("a review with the same or a smaller number for another head counts after the last one") {
        val state = stateOf(ci(2, 'a', 2))
        newReview(reviewed(2, 'b', 1), state)?.ci shouldBe ciNumber(2).copy(number = 4)
        newReview(reviewed(1, 'b', 1), state)?.ci shouldBe ciNumber(1).copy(number = 3)
    }

    test("a review of a closed pull request counts") {
        decide(*fourLocal, pull = reviewed(1, 'e', 0, fields = closed)) shouldBe Park(ALL_USED)
    }

    test("a new input on a review-cap park starts the count again") {
        val parked = stateOf(*fiveOfCi, Parked(head('e'), "review-cap", "", inputs = null))
        val records = reviewsAfterInput(reviewed(5, 'e', 1), parked)
        records.shouldContainExactly(ReviewReset(head('e')))
        val state = records.fold(parked, TicketState::plus)
        ReviewHistory(state).count shouldBe 0L
        decideReviews(state, reviewed(6, 'a', 2, marks = "repeated-defect"), CAP) shouldBe goOn
        val next = state + requireNotNull(newReview(reviewed(6, 'a', 2), state))
        ReviewHistory(next).count shouldBe 1L
    }

    test("a review that the CI finished after the park does not count after a new input") {
        val parked = stateOf(ci(1, 'a', 2), Parked(head('a'), "review-cap", "", inputs = null))
        listOf("CLEAN", null).forEach { verdict ->
            withClue(verdict) {
                val state = afterInput(reviewed(2, 'b', 1, verdict = verdict), parked)
                state.pastReviews.map { it.ci?.number }.shouldContainExactly(1, 2)
                ReviewHistory(state).count shouldBe 0L
                decideReviews(state, reviewed(3, 'c', 1), CAP) shouldBe goOn
            }
        }
    }

    test("a new input keeps the reviews of a ticket that is parked for another reason or not at all") {
        listOf(stateOf(*fiveOfCi), stateOf(*fiveOfCi, Parked(null, "size-limit", "", inputs = null))).forEach {
            reviewsAfterInput(reviewed(6, 'f', 1), it).shouldBeEmpty()
        }
    }

    test("a reset starts the count again for a ticket that is not parked") {
        val state = stateOf(*fiveOfCi).withNewReviewOf(reviewed(6, 'e', 2)) + ReviewReset(head('e'))
        state.pastReviews.map { it.ci?.number }.shouldContainExactly(1, 2, 3, 4, 5, 6)
        decideReviews(state, reviewed(6, 'e', 2), CAP) shouldBe goOn
        decideReviews(state, reviewed(7, 'f', 2), CAP) shouldBe goOn
    }

    test("a parked ticket without a pull request starts its reviews again") {
        val parked = stateOf(*fourLocal, Parked(null, "review-cap", "", inputs = null))
        reviewsAfterInput(pull = null, parked).shouldContainExactly(ReviewReset(null))
    }

    test("a damaged history parks until the reviews start again") {
        val damaged = stateOf(local('a', 1)) + OwnComment("https://r/1", recordComment("no JSON"))
        decideReviews(damaged, reviewed(1, 'a', 0), CAP) shouldBe Park(DAMAGED)
        decideReviews(damaged + local('b', 0), pull = null, CAP) shouldBe Park(DAMAGED)
        val parked = damaged + Parked(null, "review-cap", DAMAGED, inputs = null)
        val state = afterInput(reviewed(5, 'b', 2), parked)
        decideReviews(state, reviewed(6, 'c', 2), CAP) shouldBe goOn
        ReviewHistory(state).count shouldBe 0L
        decideReviews(state + OwnComment("https://r/2", recordComment("x")), pull = null, CAP) shouldBe
            Park("$DAMAGED, https://r/2")
    }
})
