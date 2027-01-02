package dev.pmcb.dispatch.github

import dev.pmcb.dispatch.process.Outcome
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainInOrder
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

private const val RECORDED_FINDING = "https://github.com/example-owner/example-repo/pull/7#discussion_r1"

private fun mark(type: String, actor: String?) =
    nodes("""{"__typename":"$type","createdAt":"$REVIEWED_AT","actor":$actor}""")

private fun results(vararg contexts: String) =
    pullRequest("commits" to checks(*contexts)).checks.newest.associate { it.name to it.result }

class PullRequestSpec : FunSpec({
    test("a recorded response has every field") {
        val recorded = checkNotNull(PullRequestSpec::class.java.getResource("pull-request.json")).readText()
        val pull = answering(recorded).reader().pullRequest(7).known()
        pull.state shouldBe PullRequestState.MERGED
        pull.isDraft shouldBe false
        pull.isFork shouldBe false
        pull.branch shouldBe "dispatch/abc-1-x"
        pull.head shouldBe HEAD
        pull.mergeable shouldBe Mergeable.UNKNOWN
        pull.mergeState shouldBe "UNKNOWN"
        pull.description shouldBe "Closes ABC-1"
        pull.descriptionHtml shouldBe "<p dir=\"auto\">Closes ABC-1</p>"
        pull.labels.nodes.map { it.name }.shouldContainExactly("re-review")
        val mark = pull.lastMark.shouldNotBeNull()
        mark.isReady shouldBe true
        mark.actor shouldBe Actor("github-actions", "Bot")
        mark.at shouldBe Instant.parse("2026-01-02T00:30:00Z")
        val checks = pull.checks
        checks.commit shouldBe HEAD
        checks.isComplete shouldBe true
        checks.newest.map { it.name to it.result }.shouldContainExactly(
            "test" to CheckResult.PASSED,
            "review/verdict" to CheckResult.PASSED,
        )
        checks.statuses.map { it.name to it.description }.shouldContainExactly(
            "review/verdict" to "CLEAN",
            "dispatch/state" to "in review",
        )
        val gate = Findings(pull, listOf("DEFECT"), defersNits = false)
        gate.all.shouldContainExactly(
            Finding("NIT", NitCategory.DOCS, "README.md:12", RECORDED_FINDING, blocks = false, isAddressed = true),
        )
        gate.reviews shouldBe 2
        gate.unanswered.shouldBeEmpty()
    }

    test("one query asks for the pull request and gets every page") {
        val gitHub = answering(page())
        gitHub.reader().pullRequest(7)
        val words = gitHub.calls.single()
        words.shouldContainInOrder("gh", "api", "graphql", "--paginate")
        listOf("owner=example-owner", "repo=example-repo", "pr=7").forEach { words shouldContain it }
    }

    test("the threads of all pages count and pages need no space between them") {
        val pages = listOf("T1", "T2", "T3").map { page("reviewThreads" to nodes(thread(null, id = it))) }
        listOf("", "\n").forEach { separator ->
            val pull = answering(pages.joinToString(separator)).reader().pullRequest(7).known()
            pull.threads.nodes.map { it.id }.shouldContainExactly("T1", "T2", "T3")
        }
    }

    test("a failed request is no answer about a pull request") {
        failing().reader().pullRequest(7).missing() shouldBe "HTTP 502: Bad Gateway"
    }

    test("a failed page is no answer although gh printed the others") {
        val gitHub = FakeGitHub { Outcome(1, page(), "HTTP 502\n") }
        gitHub.reader().pullRequest(7).missing() shouldBe "HTTP 502"
    }

    test("an unreadable pull request is no answer") {
        val outputs =
            listOf(
                "", "{}", "[]", page().dropLast(1), page() + "{",
                """{"data":null}""",
                """{"data":{"repository":null}}""",
                """{"data":{"repository":{"pullRequest":null}}}""",
                page("headRefOid" to "null"),
                page("reviewThreads" to "null"),
                page("comments" to "{}"),
                page("fixes" to nodes(commit(FIX, day = 3).replace("2026", "x"))),
            )
        outputs.forEach { answering(it).reader().pullRequest(7).missing() }
    }

    test("a pull request of a fork is marked as one") {
        pullRequest("isCrossRepository" to "true").isFork shouldBe true
    }

    test("merge conflicts that GitHub has not checked or names in a new way are unknown") {
        pullRequest("mergeable" to json("CONFLICTING")).mergeable shouldBe Mergeable.CONFLICTING
        listOf("null", json("UNKNOWN"), json("NEW")).forEach {
            pullRequest("mergeable" to it).mergeable shouldBe Mergeable.UNKNOWN
        }
    }

    test("an empty description is empty") {
        val pull = pullRequest("body" to json(""), "bodyHTML" to json(""))
        pull.description + pull.descriptionHtml shouldBe ""
    }

    test("the ready marks are the newest 20 marks without those of a draft") {
        val gitHub = answering(page())
        gitHub.reader().pullRequest(7)
        gitHub.calls.single().joinToString(" ") shouldContain "timelineItems(last: 20,"

        fun event(type: String, hour: Int) =
            """{"__typename":"$type","createdAt":"2026-01-02T0$hour:00:00Z","actor":null}"""
        val marks =
            nodes(event("ReadyForReviewEvent", 1), event("ConvertToDraftEvent", 2), event("ReadyForReviewEvent", 3))
        pullRequest("timelineItems" to marks).readyMarks.map { it.at.toString() }
            .shouldContainExactly("2026-01-02T01:00:00Z", "2026-01-02T03:00:00Z")
        pullRequest("timelineItems" to nodes()).readyMarks.shouldBeEmpty()
    }

    test("only a label change of a person counts") {
        val gitHub = answering(page())
        gitHub.reader().pullRequest(7)
        gitHub.calls.single().joinToString(" ") shouldContain
            "timelineItems(last: 100, itemTypes: [LABELED_EVENT, UNLABELED_EVENT])"

        pullRequest().lastLabelChange shouldBe null
        val person = """{"login":"person","__typename":"User"}"""
        val bot = """{"login":"app","__typename":"Bot"}"""
        listOf("LabeledEvent", "UnlabeledEvent").forEach {
            pullRequest("labelEvents" to mark(it, person)).lastLabelChange shouldBe Instant.parse(REVIEWED_AT)
            pullRequest("labelEvents" to mark(it, bot)).lastLabelChange shouldBe null
            pullRequest("labelEvents" to mark(it, null)).lastLabelChange shouldBe null
        }
    }

    test("only an approval of a person who can decide counts") {
        fun approvalOf(review: String) = pullRequest("reviews" to nodes(review)).lastApproval
        val time = Instant.parse(REVIEWED_AT)
        approvalOf(comment("", state = "APPROVED")) shouldBe time
        approvalOf(comment("Fine.", state = "APPROVED", minimized = "outdated")) shouldBe time
        approvalOf(comment("", state = "APPROVED", sentAt = "2026-01-02T05:00:00Z")) shouldBe time + 5.hours
        listOf(
            comment("", state = "DISMISSED"),
            comment("Fine.", state = "COMMENTED"),
            comment("", state = "APPROVED", association = "CONTRIBUTOR"),
            comment("", state = "APPROVED", type = "Bot"),
            comment("", state = "APPROVED", login = null),
        ).forEach { withClue(it) { approvalOf(it) shouldBe null } }
        pullRequest().lastApproval shouldBe null
    }

    test("only a thread that a person resolved counts") {
        fun countOf(vararg threads: String) = pullRequest("reviewThreads" to nodes(*threads)).threadsResolvedByPerson
        val comment = comment("x", "discussion_r1")
        val byPerson = thread(comment, resolved = true, resolvedBy = "person")
        countOf() shouldBe 0
        countOf(byPerson, byPerson, thread(comment)) shouldBe 2
        listOf(
            thread(comment, resolved = true, resolvedBy = "app[bot]"),
            thread(comment, resolved = true, resolvedBy = null),
            thread(comment, resolved = true).replace(""""resolvedBy":null,""", ""),
            thread(comment, resolved = false, resolvedBy = "person"),
        ).forEach { withClue(it) { countOf(it) shouldBe 0 } }
    }

    test("the last mark names its kind and its actor") {
        val person = """{"login":"person","__typename":"User"}"""
        pullRequest("timelineItems" to mark("ConvertToDraftEvent", person)).lastMark shouldBe
            Mark("ConvertToDraftEvent", Instant.parse(REVIEWED_AT), Actor("person", "User"))
        pullRequest("timelineItems" to mark("ConvertToDraftEvent", person)).lastMark?.isReady shouldBe false
        pullRequest("timelineItems" to mark("ReadyForReviewEvent", person)).lastMark?.actor?.isPerson shouldBe true
    }

    test("a mark of a deleted account has no actor and an unmarked pull request no mark") {
        pullRequest("timelineItems" to mark("ReadyForReviewEvent", null)).lastMark.shouldNotBeNull().actor shouldBe null
        pullRequest().lastMark shouldBe null
    }

    test("each conclusion and state has its result") {
        val conclusions =
            mapOf(
                "SUCCESS" to CheckResult.PASSED,
                "NEUTRAL" to CheckResult.NEUTRAL,
                "FAILURE" to CheckResult.FAILED,
                "CANCELLED" to CheckResult.FAILED,
                "NEW" to CheckResult.FAILED,
                null to CheckResult.FAILED,
            )
        conclusions.forEach { (conclusion, result) -> results(checkRun(conclusion)) shouldBe mapOf("test" to result) }
        val states =
            mapOf(
                "SUCCESS" to CheckResult.PASSED,
                "PENDING" to CheckResult.RUNNING,
                "EXPECTED" to CheckResult.RUNNING,
                "FAILURE" to CheckResult.FAILED,
                "ERROR" to CheckResult.FAILED,
            )
        states.forEach { (state, result) -> results(status("x", state)) shouldBe mapOf("x" to result) }
    }

    test("a check that has not ended is running") {
        listOf("QUEUED", "IN_PROGRESS", "WAITING", "NEW").forEach {
            results(checkRun(null, status = it, at = null)) shouldBe mapOf("test" to CheckResult.RUNNING)
        }
    }

    test("the newest run of a check counts in any order") {
        val old = checkRun("FAILURE", at = "2026-01-01T00:00:00Z")
        val new = checkRun("SUCCESS", at = "2026-01-02T00:00:00Z")
        results(old, new) shouldBe mapOf("test" to CheckResult.PASSED)
        results(new, old) shouldBe mapOf("test" to CheckResult.PASSED)
    }

    test("the last listed run counts if both started at the same time") {
        results(checkRun("FAILURE"), checkRun("SUCCESS")) shouldBe mapOf("test" to CheckResult.PASSED)
        results(checkRun("SUCCESS"), checkRun("FAILURE")) shouldBe mapOf("test" to CheckResult.FAILED)
    }

    test("a skipped run does not hide an older failure") {
        val pull =
            pullRequest("commits" to checks(checkRun("FAILURE"), checkRun("SKIPPED", at = "2026-01-02T00:00:00Z")))
        pull.checks.newest.map { it.result }.shouldContainExactly(CheckResult.FAILED)
        pull.checks.runs.map { it.result }.shouldContainExactly(CheckResult.FAILED, CheckResult.SKIPPED)
    }

    test("checks of the same name from another event are different checks") {
        val contexts = arrayOf(checkRun("FAILURE"), checkRun("SUCCESS", event = "push", at = "2026-01-02T00:00:00Z"))
        pullRequest("commits" to checks(*contexts)).checks.newest.map { it.result }
            .shouldContainExactly(CheckResult.FAILED, CheckResult.PASSED)
    }

    test("a check run without a workflow is read") {
        val run =
            """{"name":"app","status":"COMPLETED","conclusion":"SUCCESS",""" +
                """"startedAt":null,"checkSuite":{"app":null,"workflowRun":null}}"""
        results(run) shouldBe mapOf("app" to CheckResult.PASSED)
    }

    test("the status of the engine is no check but a status") {
        val checks = pullRequest("commits" to checks(status("dispatch/state", "FAILURE", "parked"))).checks
        checks.runs.shouldBeEmpty()
        checks.newest.shouldBeEmpty()
        checks.statuses.single().description shouldBe "parked"
    }

    test("a head without checks has none") {
        val none = nodes("""{"commit":{"oid":"$HEAD","statusCheckRollup":null}}""")
        val checks = pullRequest("commits" to none).checks
        checks.commit shouldBe HEAD
        checks.runs.shouldBeEmpty()
        checks.isComplete shouldBe true
        pullRequest("commits" to nodes()).checks.commit shouldBe null
    }

    test("checks of another commit and more checks than the page has are visible") {
        val checks = pullRequest("commits" to checks(checkRun("SUCCESS"), oid = FIX, total = 101)).checks
        checks.commit shouldBe FIX
        checks.isComplete shouldBe false
    }
})
