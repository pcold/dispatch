package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.decide.PullRequestDecision.Read
import dev.pmcb.dispatch.decide.PullRequestPlan.Steps
import dev.pmcb.dispatch.decide.PullRequestStep.ResetPushes
import dev.pmcb.dispatch.decide.PullRequestStep.Save
import dev.pmcb.dispatch.decide.PullRequestStep.StartRound
import dev.pmcb.dispatch.decide.SessionAction.MakeDraft
import dev.pmcb.dispatch.decide.SessionAction.MarkDone
import dev.pmcb.dispatch.decide.SessionAction.Park
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.Answer.Known
import dev.pmcb.dispatch.github.FIX
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.checkRun
import dev.pmcb.dispatch.github.checks
import dev.pmcb.dispatch.github.json
import dev.pmcb.dispatch.github.nodes
import dev.pmcb.dispatch.observed.ObservedSession
import dev.pmcb.dispatch.observed.Sessions
import dev.pmcb.dispatch.observed.record
import dev.pmcb.dispatch.state.Attempt
import dev.pmcb.dispatch.state.Hold
import dev.pmcb.dispatch.state.ReviewReset
import dev.pmcb.dispatch.state.Round
import dev.pmcb.dispatch.state.RoundKind
import dev.pmcb.dispatch.state.StateRecord
import dev.pmcb.dispatch.state.ciReview
import dev.pmcb.dispatch.state.localReview
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.time.Instant

private const val VERDICT = "verdict BLOCK at 0123456"
private const val UNADDRESSED = "unaddressed review findings: $VERDICT"
private const val NAMED = "fix round 1: $UNADDRESSED"
private val done = MarkDone(7, HEAD)
private val accepted = Steps(listOf(done), "")
private val known = ciReview(7, 1, HEAD, 1)

private fun round(kind: RoundKind) = Round(HEAD, kind, 1, isForCommentsOnly = false)

private fun end(
    vararg fields: Pair<String, String>,
    records: List<StateRecord> = listOf(known),
    head: String = HEAD,
    pushes: Int = 0,
    lastPush: Answer<Instant?>? = null,
    start: RoundStart? = RoundStart(Known(Sessions(emptyMap(), emptyList()))),
    settings: Array<Pair<Setting<*>, String>> = emptyArray(),
) = planReported(
    reading(*fields, head = head, pushes = pushes, lastPush = lastPush, start = start)
        .copy(ticket = TicketColumn.RESUME_QUEUED),
    stateOf(*records.toTypedArray()),
    settings(*settings),
)

private fun refused(vararg steps: PullRequestStep, reason: String) = Steps(listOf(done) + steps, reason)

class RefusedReadySpec : FunSpec({
    test("a BLOCK verdict at the head refuses ready") {
        val round = begin(round(RoundKind.FIX), UNADDRESSED, VERDICT_TASK)
        end(blocked) shouldBe refused(*round, reason = NAMED)
        end(open, blocked) shouldBe refused(MakeDraft(UNADDRESSED), *round, reason = NAMED)
    }

    test("any other result of the ready check accepts ready") {
        listOf(
            emptyArray(),
            arrayOf(open),
            arrayOf("commits" to checks()),
            arrayOf("comments" to nodes(summary("**Verdict: BLOCK** at `89abcde`"))),
            arrayOf("comments" to nodes(summary("**Verdict: BLOCK** at `0123456`", "**Verdict: CLEAN** at `0123456`"))),
            arrayOf("commits" to checks(checkRun("FAILURE"))),
            arrayOf("commits" to checks(oid = FIX), blocked),
            arrayOf("commits" to checks(checkRun("SUCCESS"), total = 101), blocked),
            arrayOf("reviewThreads" to nodes(defectThread)),
            arrayOf(conflict),
            arrayOf(running, blocked),
            arrayOf(running, commented),
        ).forEach { fields -> withClue(fields.toList()) { end(*fields) shouldBe accepted } }
        end(running, records = listOf(round(RoundKind.FIX)), pushes = 2) shouldBe accepted
    }

    test("a pull request that is not an open one of the ticket accepts ready") {
        listOf(
            "state" to json("MERGED"),
            "state" to json("CLOSED"),
            "headRefName" to json("other"),
            "isCrossRepository" to "true",
        ).forEach { withClue(it) { end(blocked, it) shouldBe accepted } }
        planReported(reading().copy(pull = Answer.Missing("x")), stateOf(), settings()) shouldBe accepted
    }

    test("the verdict at the head counts although the session reported an older commit") {
        end(blocked, head = FIX) shouldBe
            refused(*begin(round(RoundKind.FIX), UNADDRESSED, VERDICT_TASK), reason = NAMED)
    }

    test("a refused ready keeps its round although the session reported an older commit") {
        val running = Known(ObservedSession(record(), isRunning = true))
        val sessions = Known(Sessions(mapOf("ABC-1" to running), emptyList()))
        val free = Known(Sessions(emptyMap(), emptyList()))
        val slot = arrayOf<Pair<Setting<*>, String>>(Setting.SLOT_DIR to "/slots", Setting.MACHINE_MAX_JOBS to "1")
        val other = Known(Sessions(emptyMap(), listOf(running)))
        val attempt = Attempt(FIX, 1, isAskedForEdgeCases = false)
        listOf(blocked, commented, conflict).forEach { field ->
            val fields = if (field == conflict) arrayOf(blocked, conflict) else arrayOf(field)
            val atHead = end(*fields).let { it as Steps }.steps.last() as StartRound
            listOf(
                end(*fields, head = FIX, start = RoundStart(sessions)),
                end(*fields, head = FIX, start = RoundStart(other), settings = slot),
                end(*fields, head = FIX, start = RoundStart(free, openBlocker = "ABC-2")),
                end(*fields, head = FIX, records = listOf(known, Hold(FIX, isHeld = true))),
                end(*fields, head = FIX, records = listOf(known, attempt)),
            ).forEach { refusal ->
                withClue("$field $refusal") {
                    val steps = (refusal as Steps).steps
                    val saved = steps.filterIsInstance<Save>().flatMap { it.records }
                    val kept = steps.filterIsInstance<MarkDone>().single().head
                    val next =
                        planPullRequest(
                            "ABC-1",
                            reading(*fields, head = kept),
                            stateOf(known, attempt, *saved.toTypedArray()),
                            settings(),
                        )
                    (next as Steps).steps.last() shouldBe atHead
                }
            }
        }
    }

    test("a verdict counts at a head without checks or a local review") {
        val expected = refused(*begin(round(RoundKind.FIX), UNADDRESSED, VERDICT_TASK), reason = NAMED)
        end("commits" to checks(), blocked) shouldBe expected
        val local = arrayOf<Pair<Setting<*>, String>>(Setting.LOCAL_REVIEW to "review.yml")
        end(blocked, records = listOf(known, localReview(FIX, 0)), settings = local) shouldBe expected
    }

    test("a refused ready after its fix round parks without a round") {
        val reason = "the review verdict is BLOCK after a fix round at this head: $VERDICT"
        end(open, blocked, records = listOf(known, round(RoundKind.FIX))) shouldBe
            refused(MakeDraft(reason), Park("review-cap", reason), reason = reason)
    }

    test("a refused ready over a cap parks without a round") {
        val reason = "no fix round is left because of CI_CAP=2: $VERDICT"
        val parked = refused(MakeDraft(reason), Park("review-cap", reason), reason = reason)
        end(open, blocked, pushes = 2) shouldBe parked
        end(open, blocked, conflict, records = listOf(known, round(RoundKind.CONFLICT)), pushes = 2) shouldBe parked
    }

    test("a refused ready with a conflict starts a conflict round first") {
        val reason = "PR #7 has merge conflicts"
        end(blocked, conflict) shouldBe
            refused(
                *begin(conflictRound, reason, MERGE_TASK, VERDICT_TASK),
                reason = "conflict round 1: $reason",
            )
        end(blocked, conflict, records = listOf(known, round(RoundKind.CONFLICT))) shouldBe
            refused(*begin(round(RoundKind.FIX), UNADDRESSED, VERDICT_TASK), reason = NAMED)
    }

    test("a comment of a person refuses ready and starts the caps again") {
        val reason = "unanswered comments of a person: pull request"
        val round = roundFor(HEAD, "issuecomment-8")
        val task = "- comment of a person (pull request): https://github.com/o/r/pull/7#issuecomment-8"
        end(commented, pushes = 2) shouldBe
            refused(
                ResetPushes,
                Save(listOf(ReviewReset(HEAD), round)),
                StartRound(round, "fix round 1: $reason", listOf(task)),
                reason = "fix round 1: $reason",
            )
    }

    test("a refused ready saves a new review of the CI") {
        end(reviewedByCi, records = emptyList()).let { it as Steps }.steps[1] shouldBe
            Save(listOf(requireNotNull(newCiReview(observed(reviewedByCi), stateOf()))))
    }

    test("a refused ready keeps the mark of a person until a later push") {
        val round = begin(round(RoundKind.FIX), UNADDRESSED, VERDICT_TASK)
        end(open, blocked, markedByPerson) shouldBe Read.LAST_PUSH
        end(open, blocked, markedByPerson, lastPush = Known(at(1))) shouldBe refused(*round, reason = NAMED)
        end(open, blocked, markedByPerson, lastPush = Known(at(3))) shouldBe
            refused(MakeDraft(UNADDRESSED), *round, reason = NAMED)
    }

    test("a refused ready is done if nobody knows whether the mark of a person stays") {
        end(open, blocked, markedByPerson, lastPush = Answer.Missing("HTTP 502")).let { it as Steps }.steps shouldBe
            listOf(done)
    }
})
