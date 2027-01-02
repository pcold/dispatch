package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.decide.PullRequestDecision.Read
import dev.pmcb.dispatch.decide.PullRequestPlan.Steps
import dev.pmcb.dispatch.decide.PullRequestStep.ResetPushes
import dev.pmcb.dispatch.decide.PullRequestStep.Save
import dev.pmcb.dispatch.decide.PullRequestStep.StartRound
import dev.pmcb.dispatch.decide.PullRequestStep.WithdrawReady
import dev.pmcb.dispatch.decide.SessionAction.MakeDraft
import dev.pmcb.dispatch.decide.SessionAction.Park
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.Answer.Known
import dev.pmcb.dispatch.github.CommentAnchor
import dev.pmcb.dispatch.github.FIX
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.checkRun
import dev.pmcb.dispatch.github.checks
import dev.pmcb.dispatch.github.comment
import dev.pmcb.dispatch.github.engine
import dev.pmcb.dispatch.github.json
import dev.pmcb.dispatch.github.link
import dev.pmcb.dispatch.github.nodes
import dev.pmcb.dispatch.github.review
import dev.pmcb.dispatch.github.thread
import dev.pmcb.dispatch.observed.ObservedSession
import dev.pmcb.dispatch.observed.Sessions
import dev.pmcb.dispatch.observed.record
import dev.pmcb.dispatch.state.Attempt
import dev.pmcb.dispatch.state.Hold
import dev.pmcb.dispatch.state.ParkInput
import dev.pmcb.dispatch.state.Parked
import dev.pmcb.dispatch.state.ReportStage
import dev.pmcb.dispatch.state.ReviewReset
import dev.pmcb.dispatch.state.Round
import dev.pmcb.dispatch.state.RoundKind
import dev.pmcb.dispatch.state.StateRecord
import dev.pmcb.dispatch.state.Unparked
import dev.pmcb.dispatch.state.ciReview
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

private const val CONFLICTS = "PR #7 has merge conflicts"
private const val FOUND = "unaddressed review findings: DEFECT at a.sh:5"
private const val ASKED = "unanswered comments of a person: pull request"
private const val DEFECT_TASK = "- DEFECT at a.sh:5: https://github.com/o/r/pull/7#discussion_r1"
private const val COMMENT_TASK = "- comment of a person (pull request): https://github.com/o/r/pull/7#issuecomment-8"
private val defect = "reviewThreads" to nodes(defectThread)
private val attempt = Attempt(HEAD, 1, isAskedForEdgeCases = false)
private val fixRound = Round(HEAD, RoundKind.FIX, 1, isForCommentsOnly = false)
private val slots =
    arrayOf<Pair<Setting<*>, String>>(Setting.SLOT_DIR to "/slots", Setting.MACHINE_MAX_JOBS to "2")

private fun session(isRunning: Boolean = true, isDecided: Boolean = false) =
    Known(ObservedSession(record().copy(isDecided = isDecided), isRunning = isRunning))

private fun sessions(own: Int = 0, others: Int = 0) =
    Known(Sessions((1..own).associate { "ABC-${it + 1}" to session() }, List(others) { session() }))

private fun plan(
    vararg fields: Pair<String, String>,
    records: List<StateRecord> = emptyList(),
    start: RoundStart? = RoundStart(sessions()),
    settings: Array<Pair<Setting<*>, String>> = emptyArray(),
    pushes: Int = 0,
    head: String = HEAD,
) = planPullRequest(
    "ABC-1",
    reading(passingAt(head), "headRefOid" to json(head), *fields, head = head, pushes = pushes, start = start),
    stateOf(reported(ReportStage.IN_REVIEW, head), *records.toTypedArray()),
    settings(*settings),
)

private fun passingAt(head: String) = "commits" to checks(checkRun("SUCCESS"), oid = head)

private fun PullRequestPlan.steps() = shouldBeInstanceOf<Steps>().steps

private fun PullRequestPlan.started(): StartRound? = steps().filterIsInstance<StartRound>().singleOrNull()

private fun waiting(reason: String, log: String? = null) = Steps(listOf(WithdrawReady), reason, log)

class RoundSpec : FunSpec({
    test("a round is saved before it starts") {
        plan(defect) shouldBe
            Steps(listOf(WithdrawReady, *begin(fixRound, FOUND, DEFECT_TASK)), "fix round 1: $FOUND")
        plan(conflict) shouldBe
            Steps(listOf(WithdrawReady, *begin(conflictRound, CONFLICTS, MERGE_TASK)), "conflict round 1: $CONFLICTS")
    }

    test("a round that was not saved is decided again") {
        plan(defect, records = listOf(attempt)) shouldBe plan(defect)
    }

    test("a saved round that did not start is started again without another save") {
        listOf(defect to fixRound, conflict to conflictRound).forEach { (field, round) ->
            val again = plan(field, records = listOf(attempt, round))
            again.steps().filterIsInstance<Save>().shouldBeEmpty()
            again.started() shouldBe plan(field).started()
        }
        val asked = roundFor(HEAD, "issuecomment-8")
        plan(commented, records = listOf(attempt, ReviewReset(HEAD), asked), pushes = 2).steps() shouldBe
            listOf(WithdrawReady, StartRound(asked, "fix round 1: $ASKED", listOf(COMMENT_TASK)))
    }

    test("a saved round that did not start is replaced if something changed") {
        val asked = roundFor(HEAD, "issuecomment-8")
        plan(defect, commented, records = listOf(attempt, fixRound)).steps() shouldBe
            listOf(
                WithdrawReady,
                ResetPushes,
                Save(listOf(ReviewReset(HEAD), asked.copy(isForCommentsOnly = false))),
                StartRound(
                    asked.copy(isForCommentsOnly = false),
                    "fix round 1: unanswered comments of a person: pull request",
                    listOf(DEFECT_TASK, COMMENT_TASK),
                ),
            )
        plan(defect, records = listOf(attempt, fixRound), head = FIX).started()?.round shouldBe
            fixRound.copy(head = FIX)
        plan(records = listOf(attempt, fixRound)).started() shouldBe null
    }

    test("a round that did not start never uses up its head") {
        plan(defect, records = listOf(attempt, fixRound, conflictRound)).started()?.round shouldBe fixRound
        plan(defect, records = listOf(attempt, fixRound, conflictRound, attempt)).started()?.round shouldBe
            fixRound
        val parked = Parked(HEAD, "blocker-canceled:ABC-2", detail = "", inputs = null)
        val resumed = listOf(attempt, fixRound, parked, Unparked(HEAD, ParkInput.COMMENTS), attempt.copy(number = 2))
        plan(defect, records = resumed).started()?.round shouldBe fixRound
    }

    test("a head has one round of each kind") {
        val started = listOf(attempt, fixRound, attempt.copy(number = 2))
        plan(defect, records = started).started() shouldBe null
        plan(defect, conflict, records = started).started()?.round shouldBe conflictRound
        val both = started + conflictRound + attempt.copy(number = 3)
        plan(defect, conflict, records = both).started() shouldBe null
        plan(defect, records = both, head = FIX).started()?.round shouldBe fixRound.copy(head = FIX, number = 2)
        plan(conflict, records = both, head = FIX).started()?.round shouldBe conflictRound.copy(head = FIX, number = 2)
    }

    test("a round over a cap parks without a save of a round") {
        val noProgress = listOf(ciReview(7, 1, FIX, 1), ciReview(7, 2, HEAD, 1))
        listOf(defect, conflict).forEach { field ->
            listOf(plan(field, pushes = 2), plan(field, records = noProgress)).forEach { plan ->
                withClue("$field $plan") {
                    plan.steps().last().shouldBeInstanceOf<Park>().rule shouldBe "review-cap"
                    plan.steps().filterIsInstance<Save>().shouldBeEmpty()
                }
            }
            withClue(field) { plan(field, pushes = 1).started()?.round?.number shouldBe 1 }
        }
    }

    test("what a start needs is read only for a round") {
        plan(defect, start = null) shouldBe Read.ROUND_START
        plan(conflict, start = null) shouldBe Read.ROUND_START
        listOf(plan(start = null), plan(running, start = null), plan(defect, pushes = 2, start = null)).forEach {
            it.shouldBeInstanceOf<Steps>()
        }
    }

    test("a round waits for a job of its engine") {
        listOf(defect to "fix round 1: $FOUND", conflict to "conflict round 1: $CONFLICTS").forEach { (field, name) ->
            plan(field, start = RoundStart(sessions(own = 1))) shouldBe waiting(name)
            plan(field, start = RoundStart(sessions(own = 1)), settings = arrayOf(Setting.MAX_JOBS to "2"))
                .started()?.reason shouldBe name
            plan(field, start = RoundStart(Answer.Missing("no boot id"))) shouldBe waiting(name, "no boot id")
            plan(field, records = listOf(Hold(HEAD, isHeld = true))) shouldBe waiting(name)
        }
        val over = Sessions(mapOf("ABC-1" to session(isRunning = false, isDecided = true)), emptyList())
        plan(defect, start = RoundStart(Known(over))).started()?.round shouldBe fixRound
    }

    test("a round waits for its blockers") {
        listOf(defect, conflict).forEach { field ->
            plan(field, start = RoundStart(sessions(), openBlocker = "ABC-2")) shouldBe waiting("blocked by ABC-2")
        }
    }

    test("a canceled blocker parks instead of a round and comes before an open one") {
        val rule = "blocker-canceled:ABC-3"
        plan(open, conflict, start = RoundStart(sessions(), "ABC-2", "ABC-3")) shouldBe
            Steps(listOf(WithdrawReady, MakeDraft(CONFLICTS), Park(rule)), rule)
        plan(conflict, start = RoundStart(sessions(own = 1), canceledBlocker = "ABC-3")).steps() shouldBe
            listOf(WithdrawReady)
    }

    test("a round waits for a free slot of the machine") {
        listOf(defect, conflict).forEach { field ->
            val full = RoundStart(sessions(others = 2))
            plan(field, start = full, settings = slots) shouldBe waiting("waits for a free slot in /slots")
            plan(field, start = RoundStart(sessions(others = 1)), settings = slots).started()?.round?.number shouldBe 1
            plan(field, start = full).started()?.round?.number shouldBe 1
        }
    }

    test("a waiting round saves nothing but makes the pull request a draft") {
        val full = RoundStart(sessions(own = 1))
        plan(open, commented, start = full, pushes = 2).steps() shouldBe listOf(WithdrawReady, MakeDraft(ASKED))
    }

    test("a push to another head ends the wait without a round") {
        listOf(defect, commented, conflict).forEach { field ->
            withClue(field) {
                plan(field, open, "headRefOid" to json(FIX)).steps() shouldBe
                    listOf(WithdrawReady, MakeDraft("the head is $FIX, not the reported $HEAD"))
            }
        }
    }

    test("the tasks list every open item in order") {
        val nit = thread(review("**NIT** Name it.", "discussion_r2"), review("**NIT** Name it.", "discussion_r2"))
        val told = thread(null, comment("Why?", "discussion_r3"), line = null)
        val comments = nodes(comment("Rename it."), blockVerdict)
        val open = arrayOf("reviewThreads" to nodes(defectThread, nit, told), "comments" to comments)
        val tasks =
            listOf(
                DEFECT_TASK,
                "- NIT at a.sh:5: ${link("discussion_r2")}",
                "- comment of a person (a.sh:4): ${link("discussion_r3")}",
                COMMENT_TASK,
                VERDICT_TASK,
            )
        plan(*open).started()?.tasks shouldBe tasks
        plan(*open, conflict).started()?.tasks shouldBe listOf(MERGE_TASK) + tasks
    }

    test("control characters in a place become spaces in a task") {
        val told = thread(null, comment("Why?", "discussion_r3")).replace("a.sh", "a\\nb.sh")
        plan("reviewThreads" to nodes(told)).started()?.tasks shouldBe
            listOf("- comment of a person (a b.sh:5): ${link("discussion_r3")}")
    }

    test("the merge task names the base branch and the gates of the config") {
        val task =
            plan(conflict, settings = arrayOf(Setting.BASE_BRANCH to "develop", Setting.GATES to "a $1 && b"))
                .started()?.tasks?.single().orEmpty()
        task shouldBe MERGE_TASK.replace("main", "develop").replace("make test", "a $1 && b")
    }

    test("every form of a comment of a person starts a round") {
        fun told(vararg last: String) = "reviewThreads" to nodes(thread(null, *last))
        val reply = comment("And this?", "discussion_r3")
        listOf(
            told(reply) to "discussion_r3",
            told(engine("No change: it is right.", "discussion_r2"), reply) to "discussion_r3",
            told(reply, review("It is unclear.", "discussion_r4")) to "discussion_r3",
            told(comment("🤖 dispatch: is what I would write.", "discussion_r3")) to "discussion_r3",
            commented to "issuecomment-8",
            ("reviews" to nodes(comment("Rename it.", "pullrequestreview-5", state = "COMMENTED"))) to
                "pullrequestreview-5",
            ("reviews" to nodes(comment("Rename it.", "pullrequestreview-5", state = "CHANGES_REQUESTED"))) to
                "pullrequestreview-5",
        ).forEach { (field, anchor) ->
            withClue(field) { plan(field).started()?.round shouldBe roundFor(HEAD, anchor) }
        }
    }

    test("what is no open comment of a person starts no round") {
        val asked = comment("Why?", "discussion_r3")
        val answer = engine("Done, see ${link("issuecomment-8")}")
        listOf(
            "comments" to nodes(engine("Pushed.")),
            "comments" to nodes(review("Looks fine.", "issuecomment-2")),
            "comments" to nodes(comment("x", type = "Bot")),
            "comments" to nodes(comment("x", association = "NONE")),
            "comments" to nodes(comment("x", minimized = "resolved")),
            "comments" to nodes(comment(" ")),
            "comments" to nodes(comment("Rename it."), answer),
            "reviews" to nodes(comment("x", "pullrequestreview-5", state = "APPROVED")),
            "reviewThreads" to nodes(thread(null, asked, resolved = true)),
            "reviewThreads" to nodes(thread(null, asked, engine("No change: it is the style.", "discussion_r4"))),
            "reviewThreads" to nodes(thread(null, review("It is unclear."))),
            "reviewThreads" to nodes(thread(null)),
        ).forEach { withClue(it) { plan(it).started() shouldBe null } }
    }

    test("a new comment after a round starts another one at the same head") {
        val first = listOf(attempt, roundFor(HEAD, "issuecomment-7"), attempt.copy(number = 2))
        plan(commented, records = first).started()?.round shouldBe roundFor(HEAD, "issuecomment-8").copy(number = 2)
        val second = first + roundFor(HEAD, "issuecomment-8").copy(number = 2) + attempt.copy(number = 3)
        plan(commented, records = second).started() shouldBe null
        plan(commented, records = second, head = FIX).started()?.round shouldBe
            roundFor(FIX, "issuecomment-8").copy(number = 3)
    }

    test("a round for comments only leaves the head its round for findings") {
        val asked = listOf(attempt, roundFor(HEAD, "issuecomment-8"), attempt.copy(number = 2))
        plan(defect, records = asked).started()?.round shouldBe fixRound.copy(number = 2)
        plan(blocked, records = asked).started()?.round shouldBe fixRound.copy(number = 2)
        val fixed = asked + fixRound.copy(number = 2) + attempt.copy(number = 3)
        plan(defect, records = fixed).started() shouldBe null
        plan(blocked, records = fixed).steps().last().shouldBeInstanceOf<Park>().rule shouldBe "review-cap"
    }

    test("a comment with a conflict gets one round for both") {
        val round = conflictRound.copy(comments = listOf(CommentAnchor("issuecomment-8")))
        plan(conflict, commented).started() shouldBe
            StartRound(round, "conflict round 1: $CONFLICTS", listOf(MERGE_TASK, COMMENT_TASK))
        val started = listOf(attempt, round, attempt.copy(number = 2))
        plan(conflict, commented, records = started).started() shouldBe null
        val asked = "reviewThreads" to nodes(thread(null, comment("And this?", "discussion_r3")))
        plan(conflict, asked, records = started).started()?.let { it.round to it.tasks } shouldBe
            (roundFor(HEAD, "discussion_r3") to listOf("- comment of a person (a.sh:5): ${link("discussion_r3")}"))
    }
})
