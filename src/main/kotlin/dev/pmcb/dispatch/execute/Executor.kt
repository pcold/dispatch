package dev.pmcb.dispatch.execute

import dev.pmcb.dispatch.Linear
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.decide.Action
import dev.pmcb.dispatch.decide.PullRequestStep
import dev.pmcb.dispatch.decide.PullRequestStep.Queue
import dev.pmcb.dispatch.decide.PullRequestStep.Save
import dev.pmcb.dispatch.decide.PullRequestStep.WithdrawReady
import dev.pmcb.dispatch.decide.ReportAction.MoveIssue
import dev.pmcb.dispatch.decide.ReportAction.Notify
import dev.pmcb.dispatch.decide.ReportAction.ShowState
import dev.pmcb.dispatch.decide.SessionAction
import dev.pmcb.dispatch.decide.SessionAction.MarkDone
import dev.pmcb.dispatch.events.TicketEvent
import dev.pmcb.dispatch.events.WebhookEvents
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.OWN_STATUS
import dev.pmcb.dispatch.github.PullRequest
import dev.pmcb.dispatch.github.flatMap
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.process.startDetached
import dev.pmcb.dispatch.state.ReportStage
import dev.pmcb.dispatch.state.Reported
import dev.pmcb.dispatch.state.SentEvent
import dev.pmcb.dispatch.state.StateRecord
import dev.pmcb.dispatch.state.StateStore
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.isExecutable
import kotlin.io.path.isRegularFile

internal data class TicketActions(
    val ticket: String,
    val pulls: List<Int>,
    val pull: PullRequest?,
    val actions: List<Action>,
)

internal class Executor(
    private val store: StateStore,
    private val events: WebhookEvents,
    private val linear: Linear,
    private val runner: ProcessRunner,
    private val settings: Settings,
    private val log: (String) -> Unit,
) {
    fun run(tickets: List<TicketActions>) {
        val sendable = tickets.filter { it.performAll() }
        finish("could not send the events") {
            events.send(sendable.associate { it.ticket to it.pulls })
            true
        }
    }

    private fun TicketActions.performAll(): Boolean {
        val done = mutableSetOf<Action>()
        actions.all { action ->
            val isDone = perform(action)
            if (isDone) done += action
            isDone || !action.mustSucceed
        }
        return WithdrawReady !in actions || WithdrawReady in done
    }

    private fun TicketActions.perform(action: Action): Boolean =
        finish("$ticket: could not run ${action::class.simpleName}") {
            when (action) {
                is Save -> save(action.records)
                is MarkDone -> save(listOf(Reported(action.head, action.pullRequest, ReportStage.DONE)))
                is Queue -> events.queue(action.event, pulls)
                WithdrawReady -> events.withdrawReady(ticket, pulls)
                ShowState -> showState()
                MoveIssue -> true.also { linear.moveToInProgress(ticket) }
                is Notify -> notify(action.event)
                is SessionAction, is PullRequestStep -> throw IOException("this version cannot do it yet")
            }
        }

    @Suppress("CaughtExceptionLogging") // -- this logs it in dispatch.log
    private fun finish(failure: String, work: () -> Boolean): Boolean =
        try {
            work()
        } catch (error: IOException) {
            log("$failure: ${error.message}")
            false
        }

    private fun TicketActions.save(records: List<StateRecord>): Boolean =
        isDone("save its records", store.write(ticket, pulls, records))

    private fun TicketActions.showState(): Boolean {
        if (pull == null) return true
        val answer =
            store.read(ticket, pulls).flatMap { state ->
                val isKnown = state.damaged.isEmpty() || state.parked != null
                if (isKnown) store.show(pull, state) else Answer.Missing("a record is damaged")
            }
        return isDone("set the commit status $OWN_STATUS at ${pull.head}", answer)
    }

    private fun TicketActions.notify(event: TicketEvent): Boolean {
        val command = settings[Setting.NOTIFY_CMD] ?: return true
        val mark = SentEvent(event.head, "${event.id}-notified", isSent = true)
        val answer =
            store.read(ticket, pulls).flatMap { state ->
                if (state.wasSent(mark.id)) Answer.Known(Unit) else startOnce(command, event, mark)
            }
        return isDone("run NOTIFY_CMD", answer)
    }

    private fun TicketActions.startOnce(command: Path, event: TicketEvent, mark: SentEvent): Answer<Unit> {
        if (!command.isRegularFile() || !command.isExecutable()) return Answer.Missing("it is not an executable file")
        val answer = store.write(ticket, pulls, listOf(mark)).flatMap { start("$command", event) }
        if (answer is Answer.Missing) store.write(ticket, pulls, listOf(mark.copy(isSent = false)))
        return answer
    }

    @Suppress("CaughtExceptionLogging") // -- the caller logs the reason
    private fun start(command: String, event: TicketEvent): Answer<Unit> {
        val reason = event.note.replace("\u0000", "")
        val words = listOf(command, event.type.label, event.ticket, reason)
        return try {
            runner.startDetached(words, emptyMap(), settings[Setting.DISPATCH_HOME].resolve("dispatch.log"))
            Answer.Known(Unit)
        } catch (error: IOException) {
            Answer.Missing("${error.message}")
        }
    }

    private fun TicketActions.isDone(aim: String, answer: Answer<*>): Boolean {
        if (answer is Answer.Missing) log("$ticket: could not $aim: ${answer.reason}")
        return answer is Answer.Known
    }
}
