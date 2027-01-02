package dev.pmcb.dispatch.execute

import dev.pmcb.dispatch.Linear
import dev.pmcb.dispatch.Secret
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.TestClock
import dev.pmcb.dispatch.command.eventually
import dev.pmcb.dispatch.decide.Action
import dev.pmcb.dispatch.decide.PullRequestStep.Queue
import dev.pmcb.dispatch.decide.PullRequestStep.Save
import dev.pmcb.dispatch.decide.PullRequestStep.WithdrawReady
import dev.pmcb.dispatch.decide.ReportAction.MoveIssue
import dev.pmcb.dispatch.decide.ReportAction.Notify
import dev.pmcb.dispatch.decide.ReportAction.ShowState
import dev.pmcb.dispatch.decide.SessionAction.MakeDraft
import dev.pmcb.dispatch.decide.SessionAction.MarkDone
import dev.pmcb.dispatch.events.TicketEvent
import dev.pmcb.dispatch.events.WebhookEvents
import dev.pmcb.dispatch.events.WebhookTarget
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.OWN_STATUS
import dev.pmcb.dispatch.github.PullRequest
import dev.pmcb.dispatch.github.checks
import dev.pmcb.dispatch.github.pullRequest
import dev.pmcb.dispatch.github.status
import dev.pmcb.dispatch.http.HttpAnswer
import dev.pmcb.dispatch.http.HttpTransport
import dev.pmcb.dispatch.http.JsonPost
import dev.pmcb.dispatch.process.FakeProcessRunner
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.process.SystemProcessRunner
import dev.pmcb.dispatch.sandbox
import dev.pmcb.dispatch.state.EventType
import dev.pmcb.dispatch.state.ParkInput
import dev.pmcb.dispatch.state.Parked
import dev.pmcb.dispatch.state.ReportStage
import dev.pmcb.dispatch.state.Reported
import dev.pmcb.dispatch.state.Resumes
import dev.pmcb.dispatch.state.StoreTest
import dev.pmcb.dispatch.state.Unparked
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.URI
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.createDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val TICKET = "ABC-1"
private const val COMMAND = "/bin/sh"
private val confirmed = Reported(HEAD, 7, ReportStage.READY_TO_MERGE)
private val readyEvent = TicketEvent(EventType.READY, TICKET, "7-$HEAD", 7, HEAD)
private val parked = Parked(HEAD, "size-limit", "", inputs = null)
private val parkedEvent = TicketEvent(EventType.PARKED, TICKET, "1", note = "size-limit")
private val park = listOf(Queue(parkedEvent), Save(listOf(parked)), ShowState, Notify(parkedEvent))

private class ExecutorTest(
    private val notifyCommand: String? = COMMAND,
    system: ProcessRunner? = null,
    private val home: Path = Path.of("/dispatch"),
) : HttpTransport {
    val records = StoreTest()
    val log = mutableListOf<String>()
    val sent = mutableListOf<String>()
    val events =
        WebhookEvents(
            records.store,
            WebhookTarget(URI("https://hooks.example/x"), Secret("hook secret")),
            this,
            TestClock(Instant.ofEpochSecond(1_767_323_045)),
            log::add,
        )
    var start: () -> Outcome = { Outcome(0, "123\n") }
    private val bash = FakeProcessRunner(mapOf("bash" to { _ -> start() }))
    private val runner = system ?: bash
    val notified: List<List<String>> get() = bash.commands.map { it.words.drop(4) }

    override fun post(request: JsonPost): HttpAnswer {
        sent += Json.parseToJsonElement(request.body).jsonObject.getValue("id").jsonPrimitive.content
        return HttpAnswer(200, "")
    }

    fun tick(vararg tickets: TicketActions) {
        val command = listOfNotNull(notifyCommand?.let { Setting.NOTIFY_CMD to it })
        Executor(
            records.store,
            events,
            Linear(records.linear, Secret("lin_secret"), log::add),
            runner,
            Settings(mapOf(Setting.DISPATCH_HOME to "$home") + command),
            log::add,
        ).run(tickets.toList())
    }

    fun tick(actions: List<Action>) = tick(TicketActions(TICKET, listOf(7), pullNow(), actions))

    private fun pullNow(): PullRequest {
        val fields = records.statuses.lastOrNull() ?: return pullRequest()
        val (state, note) =
            listOf("state=", "description=").map { name -> fields.first { it.startsWith(name) }.removePrefix(name) }
        val shown = """{"context":${status(OWN_STATUS, state.uppercase(), note)}}"""
        return pullRequest("commits" to checks().replace("\"oid\"", "\"status\":$shown,\"oid\""))
    }

    fun shown(): List<String> = records.statuses.map { it.last().removePrefix("description=") }

    fun failCalls(isFailure: (List<String>) -> Boolean = { "POST" in it || "PATCH" in it }) {
        records.gitHub.answer = { if (isFailure(it)) Outcome(1, errors = "HTTP 502") else records.answer(it) }
    }

    fun repair() {
        records.gitHub.answer = { records.answer(it) }
    }

    fun damage() {
        records.onPulls.getValue(7)[0] += "\n{\"kind\":"
    }
}

class ExecutorSpec : FunSpec({
    test("a park is recorded and shown and told once") {
        ExecutorTest().run {
            repeat(3) { tick(park) }

            records.read(7).parked shouldBe parked
            records.recordsOf(7) shouldBe 4
            shown() shouldBe listOf("size-limit")
            sent shouldBe listOf("ABC-1-parked-1")
            notified shouldBe listOf(listOf(COMMAND, "parked", TICKET, "size-limit"))
            log shouldBe listOf("webhook: sent ABC-1-parked-1")
        }
    }

    test("each park of a ticket is told") {
        ExecutorTest().run {
            tick(park)
            tick(listOf(Save(listOf(Unparked(HEAD, ParkInput.COMMENTS))), ShowState))
            tick(listOf(ShowState))
            shown() shouldBe listOf("size-limit", "not parked")

            val second = parkedEvent.copy(key = "2", note = "review-cap")
            repeat(2) { tick(listOf(Save(listOf(parked.copy(rule = "review-cap"))), ShowState, Notify(second))) }

            shown() shouldBe listOf("size-limit", "not parked", "review-cap")
            notified.map { it.last() } shouldBe listOf("size-limit", "review-cap")
        }
    }

    test("a session that reports ready is recorded once") {
        ExecutorTest().run {
            repeat(2) { tick(listOf(MarkDone(7, HEAD))) }

            records.read(7).reported shouldBe Reported(HEAD, 7, ReportStage.DONE)
            records.recordsOf(7) shouldBe 1
        }
    }

    test("an issue is moved in Linear once") {
        ExecutorTest().run {
            records.linear.issues[TICKET] = "unstarted"
            tick(listOf(MoveIssue))
            records.linear.issues[TICKET] = "started"
            tick(listOf(MoveIssue))

            records.linear.moves shouldBe listOf(TICKET to "progress-uuid")
            log shouldBe listOf("ABC-1: moved to In Progress in Linear")
        }
    }

    test("an outdated ready event is withdrawn before it is sent") {
        ExecutorTest().run {
            repeat(2) { tick(listOf(Queue(readyEvent), WithdrawReady)) }

            sent.shouldBeEmpty()
        }
    }

    test("no event is sent while the withdrawal before it is not done") {
        val save = Save(listOf(Resumes(null, 1)))
        listOf(listOf(save, WithdrawReady), listOf(WithdrawReady)).forEach { steps ->
            ExecutorTest().run {
                events.queue(readyEvent, listOf(7))
                var writes = 0
                failCalls { ("POST" in it || "PATCH" in it) && writes++ == 0 }
                tick(steps)
                sent.shouldBeEmpty()

                repeat(2) { tick(steps) }

                sent.shouldBeEmpty()
                records.read(7).events.none { it.isWaiting } shouldBe true
            }
        }
    }

    test("the status waits until its event is saved") {
        ExecutorTest().run {
            val steps = listOf(Queue(readyEvent), Save(listOf(confirmed)))
            failCalls()
            tick(steps)
            log shouldBe listOf("ABC-1: could not save the event ready: HTTP 502")
            repair()
            records.read(7).reported shouldBe null

            repeat(2) { tick(steps) }

            records.read(7).reported shouldBe confirmed
            sent shouldBe listOf(readyEvent.id)
        }
    }

    test("a failed change is tried again without an event") {
        ExecutorTest().run {
            val steps = listOf(Save(listOf(confirmed)), Queue(readyEvent))
            var writes = 0
            failCalls { "POST" in it && writes++ == 0 }
            tick(steps)
            log shouldBe listOf("ABC-1: could not save its records: HTTP 502")
            sent.shouldBeEmpty()

            tick(steps)

            records.read(7).reported shouldBe confirmed
            sent shouldBe listOf(readyEvent.id)
        }
    }

    test("an action without an executor stops the rest of its ticket") {
        ExecutorTest().run {
            tick(listOf(MakeDraft("x"), Queue(readyEvent)))

            sent.shouldBeEmpty()
            log shouldBe listOf("ABC-1: could not run MakeDraft: this version cannot do it yet")
        }
    }

    test("a report that fails does not stop the rest") {
        ExecutorTest().run {
            records.linear.issues[TICKET] = "unstarted"
            records.linear.moveError = "no"
            failCalls { words -> words.any { "/statuses/" in it } }
            tick(listOf(MoveIssue) + park)
            log shouldBe
                listOf(
                    "ABC-1: could not move it to In Progress in Linear: no",
                    "ABC-1: could not set the commit status dispatch/state at $HEAD: HTTP 502",
                    "webhook: sent ABC-1-parked-1",
                )
            notified.size shouldBe 1

            repair()
            tick(park)
            shown() shouldBe listOf("size-limit")
            notified.size shouldBe 1
        }
    }

    test("the failure of one ticket does not stop another") {
        listOf({ Outcome(1, errors = "HTTP 502") }, { throw IOException("no space") }).forEach { fail ->
            ExecutorTest().run {
                records.gitHub.answer = { if ("7" in it) fail() else records.answer(it) }
                val save = listOf(Save(listOf(Resumes(null, 1))))

                tick(TicketActions(TICKET, listOf(7), null, save), TicketActions("ABC-2", listOf(8), null, save))

                records.recordsOf(8) shouldBe 1
                log.first().substringBefore(':') shouldBe TICKET
            }
        }
    }

    test("a ticket without actions still gets its waiting events sent") {
        ExecutorTest().run {
            tick(emptyList())
            log.shouldBeEmpty()
            events.queue(parkedEvent, listOf(7))

            tick(emptyList())

            sent shouldBe listOf("ABC-1-parked-1")
        }
    }

    test("a ticket without a pull request has no status to show") {
        ExecutorTest().run {
            repeat(2) { tick(TicketActions(TICKET, emptyList(), null, park)) }

            records.statuses.shouldBeEmpty()
            records.read().parked shouldBe parked
            notified.size shouldBe 1
        }
    }

    test("a damaged record does not end the status but a park is still told once") {
        ExecutorTest().run {
            tick(listOf(Save(listOf(Resumes(null, 1)))))
            damage()

            repeat(2) { tick(listOf(ShowState, Notify(parkedEvent))) }

            records.statuses.shouldBeEmpty()
            log.distinct() shouldBe
                listOf("ABC-1: could not set the commit status dispatch/state at $HEAD: a record is damaged")
            notified.size shouldBe 1

            tick(listOf(Save(listOf(parked)), ShowState))
            shown() shouldBe listOf("size-limit")
        }
    }

    test("without NOTIFY_CMD nothing is run or recorded") {
        ExecutorTest(notifyCommand = null).run {
            tick(listOf(Notify(parkedEvent)))

            notified.shouldBeEmpty()
            records.onPulls.keys.shouldBeEmpty()
        }
    }

    test("NOTIFY_CMD does not run before its record is saved") {
        ExecutorTest().run {
            failCalls()
            tick(listOf(Notify(parkedEvent)))
            notified.shouldBeEmpty()
            log shouldBe listOf("ABC-1: could not run NOTIFY_CMD: HTTP 502")

            repair()
            repeat(2) { tick(listOf(Notify(parkedEvent))) }
            notified.size shouldBe 1
        }
    }

    test("a record that cannot be read does not run NOTIFY_CMD again") {
        ExecutorTest().run {
            tick(listOf(Notify(parkedEvent)))
            var calls = 0
            failCalls { calls++ == 0 }
            tick(listOf(Notify(parkedEvent)))
            log shouldBe listOf("ABC-1: could not run NOTIFY_CMD: HTTP 502")

            tick(listOf(Notify(parkedEvent)))
            notified.size shouldBe 1
        }
    }

    test("a notification that did not start is tried again") {
        ExecutorTest().run {
            start = { Outcome(1, errors = "no log") }
            tick(listOf(Notify(parkedEvent)))
            log shouldBe listOf("ABC-1: could not run NOTIFY_CMD: cannot start a detached process: no log")

            start = { Outcome(0, "123\n") }
            repeat(2) { tick(listOf(Notify(parkedEvent))) }
            notified.size shouldBe 2
        }
    }

    test("a NOTIFY_CMD that cannot run is tried again when it can") {
        sandbox {
            val script = root.resolve("notify")
            ExecutorTest("$script").run {
                tick(listOf(Notify(parkedEvent)))
                script.writeText("#!/bin/sh\n")
                tick(listOf(Notify(parkedEvent)))
                script.deleteExisting()
                script.createDirectory()
                tick(listOf(Notify(parkedEvent)))
                script.deleteExisting()

                log.distinct() shouldBe listOf("ABC-1: could not run NOTIFY_CMD: it is not an executable file")
                log.size shouldBe 3
                records.onPulls.keys.shouldBeEmpty()

                script.writeText("#!/bin/sh\n")
                script.toFile().setExecutable(true)
                repeat(2) { tick(listOf(Notify(parkedEvent))) }
                notified.size shouldBe 1
            }
        }
    }

    test("NOTIFY_CMD gets any reason as one argument") {
        sandbox {
            val script = root.resolve("notify")
            val told = root.resolve("told")
            script.writeText("#!/bin/sh\nprintf '<%s>' \"\$@\" > '$root/new' && mv '$root/new' '$told'\n")
            script.toFile().setExecutable(true)
            val reason = "-n \"a\" 'b' \$(touch x) `c`; é\nd"
            val stuck = TicketEvent(EventType.STUCK, TICKET, "1", note = "$reason\u0000")

            ExecutorTest("$script", SystemProcessRunner(mapOf("PATH" to System.getenv("PATH"))), root)
                .tick(listOf(Notify(stuck)))
            eventually { told.exists() }

            told.readText() shouldBe "<stuck><ABC-1><$reason>"
        }
    }
})
