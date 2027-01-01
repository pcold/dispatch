package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.decide.SessionAction.MakeDraft
import dev.pmcb.dispatch.decide.SessionAction.MarkDone
import dev.pmcb.dispatch.decide.SessionAction.MarkStuck
import dev.pmcb.dispatch.decide.SessionAction.Park
import dev.pmcb.dispatch.decide.SessionAction.Resume
import dev.pmcb.dispatch.decide.SessionAction.SaveRecord
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.observed.RecordedState
import dev.pmcb.dispatch.observed.record
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe

private const val NO_RESULT = "without a valid DISPATCH_RESULT"
private val exitCodes = listOf(null, 0, 1, 98, 137)

private fun after(vararg actions: SessionAction) = actions.toList() + SaveRecord(record().copy(isDecided = true))

private fun resumed(reason: String, resumes: Int = 1) =
    after(MakeDraft("a resume is queued: $reason"), Resume(resumes, reason))

private fun decideResult(result: String, exitCode: Int? = 0, recorded: RecordedState = RecordedState()) =
    decide(ended("DISPATCH_RESULT: $result", exitCode), recorded)

class EndedSessionSpec : FunSpec({
    test("a ready result with exit code 0 or none makes the ticket done") {
        listOf(0, null).forEach { decideResult("ready 7 $HEAD", it) shouldBe after(MarkDone(7, HEAD)) }
    }

    test("a ready result with another exit code is resumed") {
        listOf(1, 98, 137).forEach { code ->
            decideResult("ready 7 $HEAD", code) shouldBe resumed("exit code $code $NO_RESULT")
        }
    }

    test("a ready result in another form is no result") {
        listOf(
            "ready", "ready 7", "ready $HEAD", "ready 7 ${HEAD.drop(1)}", "ready 7 ${HEAD}0", "ready 7 $HEAD.",
            "ready 7 $HEAD ", "ready  7 $HEAD", "ready #7 $HEAD", "ready 7 ${HEAD.replaceRange(0, 1, "A")}",
            "Ready 7 $HEAD", "ready 99999999999 $HEAD", "done", "",
        ).forEach { withClue(it) { decideResult(it) shouldBe resumed("exit code 0 $NO_RESULT") } }
    }

    test("only the last DISPATCH_RESULT counts") {
        val ready = "DISPATCH_RESULT: ready 7 $HEAD"
        val stuck = "DISPATCH_RESULT: stuck x"
        mapOf(
            "$stuck\n$ready" to after(MarkDone(7, HEAD)),
            "$ready\n$stuck\nBye." to after(MarkStuck("x")),
            "$ready\nDISPATCH_RESULT:" to resumed("exit code 0 $NO_RESULT"),
        ).forEach { (output, actions) -> withClue(output) { decide(ended(output)) shouldBe actions } }
    }

    test("blanks around the mark of a result do not matter") {
        listOf("DISPATCH_RESULT:stuck x", " \tDISPATCH_RESULT: \t stuck x", "Text\n\n  DISPATCH_RESULT: stuck x\n")
            .forEach { withClue(it) { decide(ended(it)) shouldBe after(MarkStuck("x")) } }
    }

    test("an output without a result line has no result") {
        listOf("", "\n", "I stopped early.", "End with DISPATCH_RESULT: stuck x", "dispatch_result: stuck x")
            .forEach { withClue(it) { decide(ended(it)) shouldBe resumed("exit code 0 $NO_RESULT") } }
    }

    test("each rule parks the ticket with every exit code") {
        val rules =
            mapOf(
                "review-cap" to Park("review-cap"),
                "size-limit" to Park("size-limit"),
                "nit-hold" to Park("nit-hold"),
                "awaiting-human" to Park("awaiting-human"),
                "blocked-by:ABC-9" to Park("blocked-by:ABC-9"),
            )
        rules.forEach { (rule, park) ->
            listOf("parked $rule", "stuck $rule", "Parked: ${rule.uppercase()}.", "STUCK. $rule").forEach { result ->
                exitCodes.forEach { withClue("$result $it") { decideResult(result, it) shouldBe after(park) } }
            }
        }
        listOf("size-limit: 600 lines", "size-limit, sorry", "size-limit; sorry", "size-limit. Sorry").forEach {
            withClue(it) { decideResult("stuck $it") shouldBe after(Park("size-limit")) }
        }
    }

    test("a longer word is no rule") {
        listOf("size-limits.txt is missing", "size-limit.txt is missing", "nit-hold-2", "the size-limit").forEach {
            withClue(it) {
                decideResult("stuck $it") shouldBe after(MarkStuck(it))
                decideResult("parked $it") shouldBe after(Park("awaiting-human", it))
            }
        }
        decideResult("parkedsize-limit") shouldBe resumed("exit code 0 $NO_RESULT")
    }

    test("a blocker must be a ticket of the team") {
        listOf("blocked-by:abc-9", "blocked-by: ABC-9, which is open", "blocked-by:ABC-9.").forEach {
            withClue(it) { decideResult("stuck $it") shouldBe after(Park("blocked-by:ABC-9")) }
        }
        listOf(
            "blocked-by:XYZ-9", "blocked-by:9", "blocked-by:ABC-0", "blocked-by:ABC-09", "blocked-by:ABC-9x",
            "blocked-by:", "blocked-by: 3 failing tests", "blocked-by: network outage", "blocked-by ABC-9",
        ).forEach {
            withClue(it) {
                decideResult("stuck $it") shouldBe after(MarkStuck(it))
                decideResult("parked $it") shouldBe after(Park("awaiting-human", it))
            }
        }
    }

    test("a question for a person is kept whole") {
        mapOf(
            "parked awaiting-human" to "",
            "parked" to "",
            "parked." to "",
            "parked awaiting-human: Which key, A or B?" to "Which key, A or B?",
            "stuck awaiting-human: Which key?" to "Which key?",
            "parked awaiting-humans must approve" to "awaiting-humans must approve",
            "parked awaiting-human-approval: X" to "awaiting-human-approval: X",
            "parked: .env needs a key" to ".env needs a key",
            "Parked. Awaiting-Human. .env needs a key" to ".env needs a key",
            "parked for a reason of its own" to "for a reason of its own",
        ).forEach { (result, question) ->
            withClue(result) { decideResult(result) shouldBe after(Park("awaiting-human", question)) }
        }
    }

    test("a long row of separators does not end the engine") {
        decideResult("parked" + " .".repeat(100_000) + " x") shouldBe after(Park("awaiting-human", "x"))
    }

    test("any other stuck result makes the ticket stuck with every exit code") {
        exitCodes.forEach {
            decideResult("stuck CI failed: no secret", it) shouldBe
                after(MarkStuck("CI failed: no secret"))
        }
        decide(ended("DISPATCH_RESULT: stuck ")) shouldBe after(MarkStuck(""))
        listOf("stuck", "Stuck x", "stuck: x", "stuckx").forEach {
            withClue(it) { decideResult(it) shouldBe resumed("exit code 0 $NO_RESULT") }
        }
    }

    test("a session without a result is resumed up to MAX_RESUMES and then stuck") {
        val reason = "exit code 1 $NO_RESULT"

        fun decideAfter(resumes: Int, limit: String) =
            decide(
                ended(exitCode = 1, record = record().copy(resumes = resumes)),
                settings = Settings(limits + (Setting.MAX_RESUMES to limit)),
            ).dropLast(1)

        decideAfter(0, "") shouldBe resumed(reason).dropLast(1)
        decideAfter(1, "") shouldBe resumed(reason, resumes = 2).dropLast(1)
        decideAfter(2, "") shouldBe listOf(MarkStuck("$reason, after 2 resumes"))
        decideAfter(3, "2") shouldBe listOf(MarkStuck("$reason, after 3 resumes"))
        decideAfter(0, "0") shouldBe listOf(MarkStuck("$reason, after 0 resumes"))
    }

    test("an end that is decided again after its resume was stored counts as one resume") {
        val last = ended(exitCode = 1, record = record().copy(resumes = 1))
        val resume = Resume(2, "exit code 1 $NO_RESULT")

        listOf(1, 2).forEach { stored -> decide(last, RecordedState(resumes = stored)) shouldContain resume }
    }

    test("a session that is gone without an exit code is resumed") {
        decide(ended(exitCode = null)) shouldBe resumed("exit code unknown $NO_RESULT")
        val earlier = record(boot = "boot-1")
        decide(ended(exitCode = null, record = earlier)) shouldBe
            resumed("exit code unknown $NO_RESULT").dropLast(1) + SaveRecord(earlier.copy(isDecided = true))
    }

    test("a stopped session is resumed with the reason of the stop unless it has a result") {
        val stopped = record().copy(stopReason = "no output for 100 seconds")
        val saved = SaveRecord(stopped.copy(isDecided = true))
        mapOf(
            "" to resumed("no output for 100 seconds").dropLast(1),
            "DISPATCH_RESULT: ready 7 $HEAD" to listOf(MarkDone(7, HEAD)),
            "DISPATCH_RESULT: parked nit-hold" to listOf(Park("nit-hold")),
            "DISPATCH_RESULT: stuck x" to listOf(MarkStuck("x")),
        ).forEach { (output, actions) ->
            withClue(output) { decide(ended(output, exitCode = null, record = stopped)) shouldBe actions + saved }
        }
    }

    test("a blocker that was already finished is a question for a person") {
        val recorded = RecordedState(finishedBlockers = setOf("ABC-8", "ABC-9"))
        val detail = "its session reported blocked-by:ABC-9 again after it was resumed because that is finished"

        decideResult("parked blocked-by:abc-9", recorded = recorded) shouldBe after(Park("awaiting-human", detail))
        decideResult("parked blocked-by:ABC-99", recorded = recorded) shouldBe after(Park("blocked-by:ABC-99"))
    }

    test("a refused push parks a session that is neither ready nor blocked by another rule") {
        mapOf("" to "of CI_CAP=4", "\n" to "of CI_CAP=4", "of CI_CAP=3\n" to "of CI_CAP=3").forEach { (file, reason) ->
            val capped = after(Park("review-cap", "a push was refused because $reason"))
            listOf("", "DISPATCH_RESULT: stuck x", "DISPATCH_RESULT: parked review-cap").forEach {
                decide(ended(it, refusedPush = file)) shouldBe capped
            }
            decide(ended("DISPATCH_RESULT: ready 7 $HEAD", refusedPush = file)) shouldBe after(MarkDone(7, HEAD))
            decide(ended("DISPATCH_RESULT: parked nit-hold", refusedPush = file)) shouldBe after(Park("nit-hold"))
            decide(ended("DISPATCH_RESULT: parked Why?", refusedPush = file)) shouldBe
                after(Park("awaiting-human", "Why?"))
        }
    }

    test("the state of the reviews is the detail of review-cap unless a push was refused") {
        val stop = "all 5 reviews are used (REVIEW_CAP)"
        val capped = ended("DISPATCH_RESULT: parked review-cap", reviewStop = stop)

        decide(capped) shouldBe after(Park("review-cap", stop))
        decide(capped.copy(reviewStop = null)) shouldBe after(Park("review-cap"))
        decide(capped.copy(refusedPush = "of CI_CAP=4")) shouldBe
            after(Park("review-cap", "a push was refused because of CI_CAP=4"))
        decide(ended("DISPATCH_RESULT: parked nit-hold", reviewStop = stop)) shouldBe after(Park("nit-hold"))
        decide(ended("DISPATCH_RESULT: ready 7 $HEAD", reviewStop = stop)) shouldBe after(MarkDone(7, HEAD))
    }

    test("a push that was refused for a DEFECT parks every session") {
        val reason = "a DEFECT that was already reported is back"
        listOf("", "ready 7 $HEAD", "parked nit-hold", "parked Why?", "stuck x").forEach {
            withClue(it) {
                decide(ended("DISPATCH_RESULT: $it", refusedPush = reason)) shouldBe
                    after(Park("review-cap", "a push was refused because $reason"))
            }
        }
    }
})
