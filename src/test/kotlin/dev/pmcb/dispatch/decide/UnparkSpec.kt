package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.decide.PullRequestStep.ResetPushes
import dev.pmcb.dispatch.decide.PullRequestStep.Save
import dev.pmcb.dispatch.decide.SessionAction.MakeDraft
import dev.pmcb.dispatch.decide.SessionAction.Resume
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.comment
import dev.pmcb.dispatch.github.engine
import dev.pmcb.dispatch.github.json
import dev.pmcb.dispatch.github.nodes
import dev.pmcb.dispatch.github.own
import dev.pmcb.dispatch.github.review
import dev.pmcb.dispatch.github.thread
import dev.pmcb.dispatch.state.Attempt
import dev.pmcb.dispatch.state.Hold
import dev.pmcb.dispatch.state.ParkInput
import dev.pmcb.dispatch.state.ParkInputs
import dev.pmcb.dispatch.state.Parked
import dev.pmcb.dispatch.state.ReviewReset
import dev.pmcb.dispatch.state.StateRecord
import dev.pmcb.dispatch.state.Unparked
import dev.pmcb.dispatch.state.ciReview
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlin.time.Instant

private val unparked = Unparked(HEAD, ParkInput.COMMENTS)
private val before = at(-1)
private val attempt = Attempt(HEAD, 1, isAskedForEdgeCases = false)

private fun parked(rule: String = "awaiting-human", comment: Instant? = before) =
    Parked(HEAD, rule, detail = "", ParkInputs(HEAD, null, comment, null, null, resolvedThreads = 0))

private fun unpark(vararg fields: Pair<String, String>, records: List<StateRecord> = listOf(parked())) =
    decideUnpark(observed(*fields), stateOf(*records.toTypedArray()))

private fun resumed(vararg records: StateRecord) =
    listOf(
        MakeDraft("a resume is queued: a change: comments"),
        Save(records.toList()),
        Resume(0, "no longer parked, because of a change: comments"),
    )

class UnparkSpec : FunSpec({
    test("a new comment of a person unparks a ticket") {
        listOf("awaiting-human", "nit-hold", "blocker-canceled:ABC-9").forEach {
            withClue(it) { unpark(commented, records = listOf(parked(it))) shouldBe resumed(unparked) }
        }
        listOf(
            "comments" to nodes(own("Go on.")),
            "comments" to nodes(comment("Go on.", association = "COLLABORATOR")),
            "reviews" to nodes(comment("Go on.", "pullrequestreview-5", state = "CHANGES_REQUESTED")),
            "reviewThreads" to nodes(thread(null, comment("Go on.", "discussion_r3"))),
            "reviewThreads" to nodes(thread(null, comment("Leave it.", "discussion_r3"), resolved = true)),
        ).forEach { withClue(it) { unpark(it) shouldBe resumed(unparked) } }
    }

    test("only a comment that is newer than the park unparks") {
        unpark(commented, records = listOf(parked(comment = at(0)))).shouldBeEmpty()
        unpark(commented, records = listOf(parked(comment = at(1)))).shouldBeEmpty()
        unpark(commented, records = listOf(parked(comment = null))) shouldBe resumed(unparked)
        unpark(commented, records = listOf(parked().copy(inputs = null))).shouldBeEmpty()
    }

    test("a review or a comment of it counts from the time it was submitted") {
        val late = at(2).toString()
        listOf(
            "reviews" to nodes(comment("Go on.", "pullrequestreview-5", state = "COMMENTED", sentAt = late)),
            "reviewThreads" to nodes(thread(null, comment("Go on.", "discussion_r3", sentAt = late))),
        ).forEach { field ->
            withClue(field) {
                unpark(field, records = listOf(parked(comment = at(1)))) shouldBe resumed(unparked)
                unpark(field, records = listOf(parked(comment = at(2)))).shouldBeEmpty()
            }
        }
    }

    test("a comment that is not one of a person does not unpark") {
        listOf(
            "comments" to nodes(),
            "comments" to nodes(engine("x")),
            "comments" to nodes(review("**DEFECT** x", "issuecomment-2")),
            "comments" to nodes(comment("x", type = "Bot")),
            "comments" to nodes(comment("x", association = "NONE")),
            "comments" to nodes(comment("x", login = null)),
            "comments" to nodes(comment("x", minimized = "outdated")),
            "reviews" to nodes(comment("x", "pullrequestreview-5", state = "APPROVED")),
            "reviewThreads" to nodes(thread(null, engine("Fixed in 1234567.", "discussion_r3"))),
        ).forEach { withClue(it) { unpark(it).shouldBeEmpty() } }
    }

    test("a comment on a fork or on a merged pull request does not unpark") {
        unpark(commented, "isCrossRepository" to "true").shouldBeEmpty()
        unpark(commented, "state" to json("MERGED")).shouldBeEmpty()
    }

    test("a ticket that is not parked is not unparked") {
        unpark(commented, records = emptyList()).shouldBeEmpty()
        unpark(commented, records = listOf(parked(), unparked, attempt)).shouldBeEmpty()
        unpark(commented, records = listOf(parked(), unparked, parked())) shouldBe resumed(unparked)
    }

    test("a resume that did not start is tried again without another save") {
        val capped = listOf(ciReview(7, 1, HEAD, 1), parked("review-cap"), ReviewReset(HEAD), unparked)
        listOf(listOf(parked(), unparked), listOf(attempt, parked(), unparked), capped).forEach {
            withClue(it) { unpark(records = it) shouldBe resumed(unparked).filterNot { step -> step is Save } }
        }
        val ready = Unparked(HEAD, ParkInput.READY)
        unpark(records = listOf(parked(), ready)).last() shouldBe
            Resume(0, "no longer parked, because of a change: ready")
        unpark("state" to json("MERGED"), records = listOf(parked(), unparked)).shouldBeEmpty()
    }

    test("a held ticket is unparked but not resumed before its release") {
        val held = listOf(parked(), Hold(HEAD, isHeld = true))
        unpark(commented, records = held) shouldBe resumed(unparked).dropLast(1)
        unpark(commented, records = held + unparked + Hold(HEAD, isHeld = false)).last() shouldBe
            resumed(unparked).last()
    }

    test("only a ticket parked at the review cap gets its reviews and pushes again") {
        val reviews = listOf(ciReview(7, 1, HEAD, 1))
        val capped = reviews + parked("review-cap")
        unpark(commented, records = capped) shouldBe listOf(ResetPushes) + resumed(ReviewReset(HEAD), unparked)
        unpark(commented, records = reviews + parked()) shouldBe resumed(unparked)
        stateOf(*capped.toTypedArray(), ReviewReset(HEAD), unparked).let { it.parked to it.reviews } shouldBe
            (null to emptyList())
    }
})
