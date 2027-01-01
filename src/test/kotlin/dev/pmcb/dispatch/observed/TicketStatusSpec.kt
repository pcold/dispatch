package dev.pmcb.dispatch.observed

import dev.pmcb.dispatch.git.Registration
import dev.pmcb.dispatch.git.TicketCheckout
import dev.pmcb.dispatch.git.Worktree
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.json
import dev.pmcb.dispatch.github.known
import dev.pmcb.dispatch.github.missing
import dev.pmcb.dispatch.github.pullRequest
import dev.pmcb.dispatch.observed.TicketStatus.Plain
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Path
import kotlin.io.path.readLines

class TicketStatusSpec : FunSpec({
    val folder = Path.of("/wt/abc-1")
    val created = Worktree.Created("dispatch/abc-1-x", HEAD, emptyList())
    val unknown = Answer.Missing("no answer")
    val running = ObservedSession(record(), isRunning = true)
    val ended = ObservedSession(record().copy(isDecided = true), isRunning = false)
    val reported = RecordedState(attempts = 1, reportedHead = HEAD, isReportChecked = true)
    val confirmed = reported.copy(confirmedHead = HEAD)

    fun checkout(worktree: Worktree) = Answer.Known(TicketCheckout(folder, worktree, null, null, null, 0))

    fun pull(vararg fields: Pair<String, String>) =
        Answer.Known(ObservedPullRequest(7, pullRequest("isDraft" to "false", *fields)))

    fun recorded(state: RecordedState) = Answer.Known(state)

    val queued =
        ObservedTicket(
            text = Answer.Known(TicketText("Fix the thing", emptyList())),
            issue = unknown,
            pull = Answer.Known(null),
            checkout = checkout(Worktree.Missing(null)),
            recorded = recorded(RecordedState()),
            session = Answer.Known(null),
        )
    val open = queued.copy(pull = pull(), checkout = checkout(created), recorded = recorded(reported))
    val merged = open.copy(pull = pull("state" to json("MERGED")))
    val everyStatus =
        mapOf(
            queued to Plain.QUEUED,
            open.copy(session = Answer.Known(running)) to TicketStatus.Running(record()),
            queued.copy(session = Answer.Known(ended)) to Plain.WAITING,
            open.copy(recorded = recorded(reported.copy(stuck = "no luck"))) to TicketStatus.Stuck("no luck"),
            open.copy(recorded = recorded(reported.copy(parked = "nit-hold"))) to TicketStatus.Parked("nit-hold"),
            open.copy(recorded = recorded(reported.copy(isReportChecked = false))) to Plain.DONE,
            open to Plain.IN_REVIEW,
            open.copy(recorded = recorded(confirmed)) to Plain.READY_TO_MERGE,
            merged to Plain.MERGED,
            merged.copy(checkout = checkout(Worktree.Missing(null))) to Plain.REMOVED,
        )

    fun ObservedTicket.shouldBe(status: TicketStatus) = this.status shouldBe Answer.Known(status)

    test("each status comes from what was observed") {
        everyStatus.forEach { (ticket, status) -> ticket.shouldBe(status) }
    }

    test("the statuses are those of the transition table") {
        val table = Path.of("transitions.txt").readLines().flatMap { it.split(' ') }.toSet()

        everyStatus.values.map { ((it as? Plain)?.name ?: it::class.simpleName)?.lowercase() }.toSet() shouldBe table
    }

    test("a ticket without a text or with a foreign directory is stuck") {
        val noText = TicketStatus.Stuck("no ticket file")
        queued.copy(text = Answer.Known(null)).shouldBe(noText)
        queued.copy(text = Answer.Known(TicketText("", emptyList()))).shouldBe(noText)
        queued.copy(checkout = checkout(Worktree.Foreign))
            .shouldBe(TicketStatus.Stuck("$folder exists but was not created by the dispatcher"))
    }

    test("a ticket waits after an attempt without a report") {
        queued.copy(recorded = recorded(RecordedState(attempts = 1))).shouldBe(Plain.WAITING)
        open.copy(recorded = recorded(RecordedState()), session = Answer.Known(ended)).shouldBe(Plain.WAITING)
    }

    test("an ended session counts as running until its end is decided") {
        val undecided = Answer.Known(ObservedSession(record(), isRunning = false))
        listOf(queued, open, merged).forEach {
            it.copy(session = undecided).shouldBe(TicketStatus.Running(record()))
        }
    }

    test("a ticket is done only until its report is checked although the record of its session stays") {
        listOf(null, ended).map { open.copy(session = Answer.Known(it)) }.forEach { ticket ->
            ticket.copy(recorded = recorded(confirmed.copy(isReportChecked = false))).shouldBe(Plain.DONE)
            ticket.shouldBe(Plain.IN_REVIEW)
            ticket.copy(recorded = recorded(confirmed)).shouldBe(Plain.READY_TO_MERGE)
        }
    }

    test("a ticket is ready to merge only with a clean open pull request at the confirmed head") {
        val ready = open.copy(recorded = recorded(confirmed))
        listOf(
            "isDraft" to "true",
            "state" to json("CLOSED"),
            "headRefOid" to json("other"),
            "mergeStateStatus" to json("BLOCKED"),
        ).forEach { ready.copy(pull = pull(it)).shouldBe(Plain.IN_REVIEW) }
    }

    test("a merge ends a parked or stuck ticket but not a running session") {
        val stopped = recorded(reported.copy(parked = "nit-hold", stuck = "no luck"))
        merged.copy(recorded = stopped).shouldBe(Plain.MERGED)
        merged.copy(recorded = unknown).shouldBe(Plain.MERGED)
        merged.copy(session = Answer.Known(running)).shouldBe(TicketStatus.Running(record()))
    }

    test("a merged ticket is removed only once git has forgotten its worktree") {
        val registered = Worktree.Missing(Registration("$folder", null, HEAD))
        merged.copy(checkout = checkout(registered)).shouldBe(Plain.MERGED)
    }

    test("an unknown part that decides the status keeps it unknown") {
        listOf(
            queued.copy(session = unknown),
            queued.copy(pull = unknown),
            open.copy(recorded = unknown),
            merged.copy(checkout = unknown),
            queued.copy(checkout = unknown),
            queued.copy(text = unknown),
        ).forEach { it.status.missing() shouldContain "no answer" }
    }

    test("an unknown part that does not decide the status changes nothing") {
        val blind = open.copy(text = unknown, checkout = unknown)
        blind.status.known() shouldBe Plain.IN_REVIEW
        blind.copy(session = Answer.Known(running), pull = unknown, recorded = unknown)
            .shouldBe(TicketStatus.Running(record()))
    }
})
