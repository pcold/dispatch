package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.decide.SessionAction.MakeDraft
import dev.pmcb.dispatch.decide.SessionAction.MarkDone
import dev.pmcb.dispatch.decide.SessionAction.Resume
import dev.pmcb.dispatch.decide.SessionAction.SaveRecord
import dev.pmcb.dispatch.decide.SessionAction.StopProcesses
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.observed.LIVING
import dev.pmcb.dispatch.observed.RecordedState
import dev.pmcb.dispatch.observed.SessionRecord
import dev.pmcb.dispatch.observed.TicketStatus
import dev.pmcb.dispatch.observed.TicketStatus.Plain
import dev.pmcb.dispatch.observed.record
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlin.time.Duration.Companion.seconds

private class Watch(var record: SessionRecord = record()) {
    fun at(second: Int, logSize: Long = second.toLong(), branchHead: String? = "$second"): String? {
        val actions = decide(living(record, logSize, branchHead), clock = second.seconds)
        actions.filterIsInstance<SaveRecord>().forEach { record = it.record }
        actions.filterIsInstance<StopProcesses>() shouldBe
            listOfNotNull(StopProcesses(listOf(LIVING)).takeIf { record.stopReason != null })
        return record.stopReason
    }
}

class RunningSessionSpec : FunSpec({
    test("a session without output is stopped after STALL_TIMEOUT") {
        val watch = Watch()
        watch.at(5_000, logSize = 0).shouldBeNull()
        watch.at(5_099, logSize = 0).shouldBeNull()
        watch.at(5_100, logSize = 3).shouldBeNull()
        watch.at(5_199, logSize = 3).shouldBeNull()
        watch.at(5_200, logSize = 3) shouldBe "no output for 100 seconds"
    }

    test("a session without commits is stopped after PROGRESS_TIMEOUT") {
        val watch = Watch()
        watch.at(5_000, branchHead = "a").shouldBeNull()
        watch.at(5_090, branchHead = "a").shouldBeNull()
        watch.at(5_099, branchHead = "b").shouldBeNull()
        watch.at(5_198, branchHead = "b").shouldBeNull()
        watch.at(5_298, branchHead = "b").shouldBeNull()
        watch.at(5_299, branchHead = "b") shouldBe "no commits for 200 seconds"
    }

    test("a branch that git cannot read is neither a commit nor a stall") {
        val watch = Watch()
        watch.at(0, branchHead = "a").shouldBeNull()
        watch.at(90, branchHead = null).shouldBeNull()
        watch.at(180, branchHead = "a").shouldBeNull()
        watch.at(200, branchHead = null).shouldBeNull()
        watch.at(201, branchHead = "a") shouldBe "no commits for 200 seconds"
    }

    test("output and commits do not extend JOB_BUDGET") {
        val watch = Watch()
        (0..299 step 23).forEach { watch.at(it).shouldBeNull() }
        watch.at(299).shouldBeNull()
        watch.at(300) shouldBe "over budget of 300 seconds"
    }

    test("the first of several timers gives the reason") {
        val start = Watch().apply { at(0, logSize = 0, branchHead = "a") }.record

        Watch(start).at(300, logSize = 0, branchHead = "a") shouldBe "over budget of 300 seconds"
        Watch(start).at(299, logSize = 0, branchHead = "a") shouldBe "no output for 100 seconds"
    }

    test("a new attempt has its full time") {
        val last = Watch().apply { at(0, branchHead = "a") }.record

        Watch(last).at(300) shouldBe "over budget of 300 seconds"
        Watch(last.copy(attempt = last.attempt + 1)).at(300).shouldBeNull()
    }

    test("a clock that stands still or starts again stops nothing") {
        val watch = Watch()
        repeat(3) { watch.at(5_000, logSize = 0, branchHead = "a").shouldBeNull() }
        watch.at(50, logSize = 0, branchHead = "a").shouldBeNull()
        watch.at(149, logSize = 0, branchHead = "a").shouldBeNull()
        watch.at(150, logSize = 0, branchHead = "a") shouldBe "no output for 100 seconds"
    }

    test("the record is saved only when it changes") {
        val first = decide(living()).single() as SaveRecord

        decide(living(first.record)).shouldBeEmpty()
    }

    test("the reason is saved before the session and its leftovers are stopped") {
        val started = Watch().apply { at(0, logSize = 0) }.record
        val reading = living(started, leftovers = listOf(43L, LIVING))
        val actions = decide(reading, clock = 100.seconds)

        actions.map { it::class } shouldBe listOf(SaveRecord::class, StopProcesses::class)
        (actions.first() as SaveRecord).record.stopReason shouldBe "no output for 100 seconds"
        actions.last() shouldBe StopProcesses(listOf(LIVING, 43L))
    }

    test("a session that is still there is stopped again for the same reason") {
        val watch =
            Watch().apply {
                at(0, logSize = 0)
                at(100, logSize = 0)
            }

        watch.at(101, logSize = 9) shouldBe "no output for 100 seconds"
        watch.at(400, logSize = 9) shouldBe "no output for 100 seconds"
    }

    test("a leftover session is stopped before its result counts") {
        val ready = ended("DISPATCH_RESULT: ready 7 $HEAD", exitCode = null)

        decide(ready.copy(leftovers = listOf(43L, 44L))) shouldBe listOf(StopProcesses(listOf(43L, 44L)))
        decide(ready).first() shouldBe MarkDone(7, HEAD)
    }

    test("a process id from an earlier boot is never stopped") {
        val earlier = ended(exitCode = null, record = record(boot = "boot-1"))

        decide(earlier.copy(leftovers = listOf(43L))) shouldBe listOf(StopProcesses(listOf(43L)))
        decide(earlier).filterIsInstance<StopProcesses>().shouldBeEmpty()
    }

    test("a session with an exit code is not stopped") {
        val reading = living(record().copy(stopReason = "x"), leftovers = listOf(43L))
        val actions = decide(reading.copy(exitCode = 0, output = "DISPATCH_RESULT: ready 7 $HEAD"))

        actions.first() shouldBe MarkDone(7, HEAD)
        actions.filterIsInstance<StopProcesses>().shouldBeEmpty()
    }

    test("a session is decided only once") {
        val decided = (decide(ended()).last() as SaveRecord).record

        decide(ended(record = decided), RecordedState(resumes = 1)).shouldBeEmpty()
    }

    test("a stuck ticket is retried with all resumes when it is queued again and not held") {
        val stuck = TicketStatus.Stuck("no secret")

        decideRetry(stuck, isHeld = false, isQueued = true) shouldBe
            listOf(MakeDraft("a retry is queued"), Resume(0, "it was stuck: no secret"))
        decideRetry(stuck, isHeld = true, isQueued = true).shouldBeEmpty()
        decideRetry(stuck, isHeld = false, isQueued = false).shouldBeEmpty()
    }

    test("a queue line retries no ticket with another status") {
        (Plain.entries + TicketStatus.Parked("nit-hold") + TicketStatus.Running(record())).forEach {
            withClue(it) { decideRetry(it, isHeld = false, isQueued = true).shouldBeEmpty() }
        }
    }
})
