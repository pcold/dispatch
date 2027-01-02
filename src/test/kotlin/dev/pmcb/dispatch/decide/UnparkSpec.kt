package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.decide.PullRequestDecision.Read
import dev.pmcb.dispatch.decide.PullRequestPlan.Steps
import dev.pmcb.dispatch.decide.PullRequestStep.Queue
import dev.pmcb.dispatch.decide.PullRequestStep.ResetPushes
import dev.pmcb.dispatch.decide.PullRequestStep.Save
import dev.pmcb.dispatch.decide.PullRequestStep.WithdrawReady
import dev.pmcb.dispatch.decide.SessionAction.MakeDraft
import dev.pmcb.dispatch.decide.SessionAction.Resume
import dev.pmcb.dispatch.events.TicketEvent
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.Answer.Known
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.comment
import dev.pmcb.dispatch.github.engine
import dev.pmcb.dispatch.github.json
import dev.pmcb.dispatch.github.nodes
import dev.pmcb.dispatch.github.own
import dev.pmcb.dispatch.github.review
import dev.pmcb.dispatch.github.thread
import dev.pmcb.dispatch.state.Attempt
import dev.pmcb.dispatch.state.EventType
import dev.pmcb.dispatch.state.Hold
import dev.pmcb.dispatch.state.ParkInput
import dev.pmcb.dispatch.state.ParkInputs
import dev.pmcb.dispatch.state.Parked
import dev.pmcb.dispatch.state.ReadyMark
import dev.pmcb.dispatch.state.ReviewReset
import dev.pmcb.dispatch.state.StateRecord
import dev.pmcb.dispatch.state.Unparked
import dev.pmcb.dispatch.state.ciReview
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlin.time.Instant

private val unparked = Unparked(HEAD, ParkInput.COMMENTS)
private val before = at(-1)
private val closed = "state" to json("CLOSED")
private val attempt = Attempt(HEAD, 1, isAskedForEdgeCases = false)

private fun parked(rule: String = "awaiting-human", comment: Instant? = before, ready: Instant? = null) =
    Parked(HEAD, rule, detail = "", ParkInputs(HEAD, null, comment, ready, null, resolvedThreads = 0))

private val parkedReady = parked(ready = at(2))

private fun plan(
    vararg fields: Pair<String, String>,
    records: List<StateRecord> = listOf(parked()),
    lastPush: Answer<Instant?>? = null,
) = decideParked(
    ParkReading("ABC-1", Known(observed(open, *fields)), Known(HEAD), at(9), lastPush = lastPush),
    stateOf(*records.toTypedArray()),
)

private fun unpark(vararg fields: Pair<String, String>, records: List<StateRecord> = listOf(parked())) =
    plan(*fields, records = records).steps()

private fun resumed(vararg records: StateRecord) =
    listOf(
        MakeDraft("a resume is queued: a change: comments"),
        Save(records.toList()),
        Resume(0, "no longer parked, because of a change: comments"),
    )

private val kept = resumed(unparked).drop(1)

private val merged =
    listOf(WithdrawReady, Queue(TicketEvent(EventType.MERGED, "ABC-1", "7", 7, HEAD, "PR #7 is merged")))

private fun PullRequestPlan.steps() = shouldBeInstanceOf<Steps>().steps

class UnparkSpec : FunSpec({
    test("a new comment of a person unparks a ticket") {
        listOf("awaiting-human", "nit-hold").forEach {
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
        unpark(commented, records = listOf(parked().copy(inputs = null))) shouldBe
            listOf(Save(listOf(parked(comment = at(0)))))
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
            "reviewThreads" to nodes(thread(null, engine("Fixed in 1234567.", "discussion_r3"))),
        ).forEach { withClue(it) { unpark(it).shouldBeEmpty() } }
    }

    test("a comment on a fork or on a merged pull request does not unpark") {
        unpark(commented, "isCrossRepository" to "true").shouldBeEmpty()
        unpark(commented, "state" to json("MERGED")) shouldBe merged
    }

    test("a comment on a closed pull request does nothing") {
        listOf(listOf(parked()), listOf(parked("review-cap")), listOf(attempt, parked())).forEach { records ->
            withClue(records) {
                plan(commented, closed, records = records) shouldBe Steps(emptyList(), "")
                plan(commented, closed, markedByPerson, records = records) shouldBe Steps(emptyList(), "")
            }
        }
        unpark(commented, closed, records = listOf(parked(), unparked)) shouldBe listOf(resumed().last())
    }

    test("a queued resume goes on without a draft after its pull request was closed") {
        val queued = listOf(parked(), unparked)
        val held = queued + Hold(HEAD, isHeld = true)
        listOf(arrayOf(closed), arrayOf(closed, commented), arrayOf(closed, markedByPerson)).forEach { fields ->
            withClue(fields.toList()) {
                unpark(*fields, records = queued) shouldBe listOf(resumed().last())
                unpark(*fields, records = held).shouldBeEmpty()
                unpark(*fields, records = held + Hold(HEAD, isHeld = false)) shouldBe listOf(resumed().last())
                unpark(*fields, records = queued + attempt).shouldBeEmpty()
            }
        }
    }

    test("a ticket whose pull request is a draft resumes without another draft") {
        unpark(commented, "isDraft" to "true") shouldBe kept
        unpark(commented, "isDraft" to "true", markedByPerson, records = listOf(parkedReady)) shouldBe kept
    }

    test("a resume keeps the ready mark of a person until a later push") {
        val records = listOf(parkedReady)
        plan(commented, markedByPerson, records = records) shouldBe Read.LAST_PUSH
        listOf(at(1), at(2), null).forEach { push ->
            withClue("$push") {
                plan(commented, markedByPerson, records = records, lastPush = Known(push)).steps() shouldBe kept
            }
        }
        plan(commented, markedByPerson, records = records, lastPush = Known(at(3))).steps() shouldBe resumed(unparked)
        val ready = listOf(parked(), Unparked(HEAD, ParkInput.READY))
        plan(markedByPerson, records = ready, lastPush = Known(at(1))).steps() shouldBe
            listOf(Resume(0, "no longer parked, because of a change: ready"))
    }

    test("a resume does not keep the ready mark of a bot or of the engine") {
        unpark(commented, marks(ready(2, "Bot"))) shouldBe resumed(unparked)
        unpark(commented, markedByPerson, records = listOf(ReadyMark(HEAD, 7, previous = null), parkedReady)) shouldBe
            resumed(unparked)
    }

    test("an unknown last push keeps the ticket parked") {
        val capped = listOf(ciReview(7, 1, HEAD, 1), parked("review-cap", ready = at(2)))
        plan(commented, markedByPerson, records = capped, lastPush = Answer.Missing("HTTP 502")) shouldBe
            Steps(
                emptyList(),
                "a resume is queued: a change: comments",
                "could not read when the branch of PR #7 was last pushed: HTTP 502",
            )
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
        unpark("state" to json("MERGED"), records = listOf(parked(), unparked)) shouldBe merged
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
