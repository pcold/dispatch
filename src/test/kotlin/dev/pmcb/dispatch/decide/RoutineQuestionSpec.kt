package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.decide.SessionAction.ClosePullRequests
import dev.pmcb.dispatch.decide.SessionAction.MakeDraft
import dev.pmcb.dispatch.decide.SessionAction.MarkDone
import dev.pmcb.dispatch.decide.SessionAction.MarkStuck
import dev.pmcb.dispatch.decide.SessionAction.MergeBase
import dev.pmcb.dispatch.decide.SessionAction.Park
import dev.pmcb.dispatch.decide.SessionAction.Resume
import dev.pmcb.dispatch.decide.SessionAction.SaveRecord
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.Answer.Known
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.ListedPullRequest
import dev.pmcb.dispatch.github.PullRequestState
import dev.pmcb.dispatch.observed.record
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

private const val OWN = 7
private val decided = SaveRecord(record().copy(isDecided = true))

private fun pull(
    number: Int,
    title: String = "ABC-1: x",
    branch: String = "someone/fix",
    base: String = "main",
) = ListedPullRequest(number, title, PullRequestState.OPEN, branch, base, HEAD, isDraft = false, isFork = false)

private val own = pull(OWN, branch = "dispatch/abc-1-x")
private val replaceable = Known(TicketPulls(OWN, listOf(own, pull(3))))
private val mergeable = Known(BaseMerge(incoming = listOf("fix.txt"), unsaved = emptyList()))

private fun facts(pulls: Answer<TicketPulls> = replaceable, merge: Answer<BaseMerge> = mergeable) =
    RoutineFacts(pulls, merge)

private fun decideResult(result: String, facts: RoutineFacts = facts(), exitCode: Int? = 0) =
    decide(ended("DISPATCH_RESULT: $result", exitCode, routine = facts))

private fun List<SessionAction>.effects() = filter { it is ClosePullRequests || it is MergeBase }

private fun List<SessionAction>.answer() = filterIsInstance<Resume>().single().answer

private fun superseded(ownPull: Int?, vararg open: ListedPullRequest) =
    decideResult("parked superseded-pr", facts(pulls = Known(TicketPulls(ownPull, open.toList()))))

private fun brokenBase(incoming: List<String>, unsaved: List<String>) =
    decideResult("parked base-broken", facts(merge = Known(BaseMerge(incoming, unsaved))))

class RoutineQuestionSpec : FunSpec({
    test("each code runs its rule and then resumes the session with the answer") {
        val effects =
            mapOf(
                "superseded-pr" to ClosePullRequests(listOf(3), replacedBy = OWN),
                "base-broken" to MergeBase,
            )
        RoutineQuestion.entries.map { it.code } shouldBe effects.keys.toList()
        effects.forEach { (code, effect) ->
            listOf(null, 0, 1, 98, 137).forEach { exitCode ->
                withClue("$code $exitCode") {
                    val actions = decideResult("parked $code", exitCode = exitCode)
                    val reason = "its session reported $code"
                    actions shouldBe
                        listOf(
                            MakeDraft("a resume is queued: $reason"),
                            effect,
                            Resume(1, reason, actions.answer()),
                            decided,
                        )
                }
            }
        }
        decideResult("parked superseded-pr").answer() shouldContain "closed #3"
        decideResult("parked base-broken").answer() shouldContain "merged origin/main"
    }

    test("the prompt lists each code with its rule") {
        val lines = routineRules.lines()
        lines shouldHaveSize 2
        lines[0] shouldContain "- superseded-pr: "
        lines[0] shouldContain "closes"
        lines[1] shouldContain "- base-broken: "
        lines[1] shouldContain "merges"
    }

    test("a code is read in each form that a rule can have") {
        listOf(
            "stuck base-broken", "Parked: BASE-BROKEN.", "parked base-broken: the gate fails on main",
            "parked base-broken, sorry", "parked. base-broken",
        ).forEach { withClue(it) { decideResult(it).effects() shouldBe listOf(MergeBase) } }
    }

    test("a code as the question of awaiting-human is decided by its rule") {
        listOf(
            "parked awaiting-human: base-broken", "parked awaiting-human base-broken",
            "stuck Awaiting-Human: Base-Broken. ", "parked, base-broken",
        ).forEach { withClue(it) { decideResult(it).effects() shouldBe listOf(MergeBase) } }
    }

    test("a question in words parks for a person although it contains a code") {
        listOf("Is this base-broken?", "base-broken or my own bug?", "superseded-pr: may I close #9?").forEach {
            withClue(it) {
                decideResult("parked awaiting-human: $it") shouldBe listOf(Park("awaiting-human", it), decided)
            }
        }
    }

    test("an unknown code parks for a person") {
        listOf("flaky-test", "base-broken-again", "base-brokenly", "superseded", "base_broken", "pr-superseded")
            .forEach {
                withClue(it) { decideResult("parked $it") shouldBe listOf(Park("awaiting-human", it), decided) }
            }
        decideResult("stuck base-broken-again") shouldBe listOf(MarkStuck("base-broken-again"), decided)
    }

    test("a code without parked is no result") {
        listOf("base-broken", "ready base-broken").forEach {
            withClue(it) {
                val actions = decideResult(it)
                actions.effects().shouldBeEmpty()
                actions.answer() shouldBe ""
            }
        }
    }

    test("every older pull request of the ticket is closed") {
        superseded(OWN, pull(5, title = "x", branch = "someone/ABC-1-try"), own, pull(3)).effects() shouldBe
            listOf(ClosePullRequests(listOf(3, 5), replacedBy = OWN))
    }

    test("a newer pull request that a person opened stays open") {
        superseded(OWN, pull(9), own, pull(3)).effects() shouldBe listOf(ClosePullRequests(listOf(3), OWN))
        val onlyNewer = superseded(OWN, pull(9), own)
        onlyNewer.effects().shouldBeEmpty()
        onlyNewer.answer() shouldContain "No open pull request of this ticket for main is older than #7"
    }

    test("an older pull request of another ticket or for another base branch stays open") {
        superseded(
            OWN,
            own,
            pull(2, title = "ABC-11: x", branch = "dispatch/abc-11-x"),
            pull(4, title = "Revert ABC-1: x"),
            pull(5, base = "release"),
        ).effects().shouldBeEmpty()
    }

    test("nothing is closed while the ticket has no open pull request of its own") {
        listOf(superseded(null), superseded(null, pull(3)), superseded(OWN, pull(3))).forEach {
            it.effects().shouldBeEmpty()
            it.answer() shouldContain "has no open pull request"
        }
    }

    test("pull requests that cannot be read are not closed") {
        val actions = decideResult("parked superseded-pr", facts(pulls = Answer.Missing("HTTP 502")))

        actions.effects().shouldBeEmpty()
        actions.answer() shouldContain "HTTP 502"
        actions.answer() shouldContain "Report superseded-pr again"
    }

    test("an ignored file blocks the merge of the base branch") {
        val actions = brokenBase(incoming = listOf("fix.txt", "local.env"), unsaved = listOf("notes.txt", "local.env"))

        actions.effects().shouldBeEmpty()
        actions.answer() shouldContain "local.env"
        actions.answer() shouldContain "merge origin/main yourself"
    }

    test("a file and a folder in the same place block the merge of the base branch") {
        listOf(
            "build/a.txt" to "build/",
            "build/a.txt" to "build",
            "a/b/c.txt" to "a/",
            "config" to "config/local.env",
            "Local.env" to "local.env",
        ).forEach { (incoming, unsaved) ->
            withClue("$incoming $unsaved") {
                brokenBase(listOf(incoming), listOf(unsaved)).effects().shouldBeEmpty()
            }
        }
    }

    test("files in other places do not block the merge of the base branch") {
        brokenBase(
            incoming = listOf("build.gradle.kts", "a/b.txt", "fix.txt"),
            unsaved = listOf("build/", "b.txt", "a/b.txt.orig", "fix"),
        ).effects() shouldBe listOf(MergeBase)
    }

    test("a base branch without a new change is not merged") {
        val actions = brokenBase(incoming = emptyList(), unsaved = listOf("local.env"))

        actions.effects().shouldBeEmpty()
        actions.answer() shouldContain "already has every change of origin/main"
    }

    test("a worktree that cannot be read is not merged into") {
        val actions = decideResult("parked base-broken", facts(merge = Answer.Missing("git fetch failed")))

        actions.effects().shouldBeEmpty()
        actions.answer() shouldContain "git fetch failed"
        actions.answer() shouldContain "merge origin/main yourself"
    }

    test("the answer names the base branch of the config") {
        val settings = Settings(limits + (Setting.BASE_BRANCH to "trunk"))

        decide(ended("DISPATCH_RESULT: parked base-broken", routine = facts()), settings = settings)
            .answer() shouldContain "merged origin/trunk"
    }

    test("a code that is reported after MAX_RESUMES makes the ticket stuck and changes nothing") {
        fun decideAfter(resumes: Int) =
            decide(
                ended(
                    "DISPATCH_RESULT: parked base-broken",
                    record = record().copy(resumes = resumes),
                    routine = facts(),
                ),
            ).dropLast(1)

        decideAfter(1).filterIsInstance<Resume>().single().resumes shouldBe 2
        decideAfter(2) shouldBe listOf(MarkStuck("its session reported base-broken, after 2 resumes"))
    }

    test("a refused push parks a session that reports a code") {
        decide(ended("DISPATCH_RESULT: parked base-broken", refusedPush = "of CI_CAP=3", routine = facts())) shouldBe
            listOf(Park("review-cap", "a push was refused because of CI_CAP=3"), decided)
    }

    test("a stopped session that reports a code gets the answer") {
        val stopped = record().copy(stopReason = "no output for 100 seconds")
        decide(ended("DISPATCH_RESULT: parked base-broken", null, record = stopped, routine = facts()))
            .effects() shouldBe listOf(MergeBase)
    }

    test("a result without a code changes no pull request and no branch") {
        decideResult("ready 7 $HEAD") shouldBe listOf(MarkDone(OWN, HEAD), decided)
        listOf("parked nit-hold", "stuck x", "").forEach { decideResult(it).effects().shouldBeEmpty() }
    }
})
