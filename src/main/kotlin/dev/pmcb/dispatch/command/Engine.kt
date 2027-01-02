package dev.pmcb.dispatch.command

import dev.pmcb.dispatch.Linear
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.GitHubReader
import dev.pmcb.dispatch.github.GitHubWriter
import dev.pmcb.dispatch.github.flatMap
import dev.pmcb.dispatch.github.map
import dev.pmcb.dispatch.http.HttpTransport
import dev.pmcb.dispatch.observed.Observed
import dev.pmcb.dispatch.observed.ObservedPullRequest
import dev.pmcb.dispatch.observed.Observer
import dev.pmcb.dispatch.observed.RecordedState
import dev.pmcb.dispatch.observed.SessionRecords
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.process.Processes
import dev.pmcb.dispatch.state.ReportStage
import dev.pmcb.dispatch.state.StateStore
import dev.pmcb.dispatch.state.TicketState
import dev.pmcb.dispatch.state.note
import kotlin.time.Clock

internal class Engine(
    val runner: ProcessRunner,
    val settings: Settings,
    transport: HttpTransport,
    processes: Processes,
    val log: (String) -> Unit,
) {
    val sessions = SessionRecords(settings, processes)
    private val gitHub = GitHubReader(runner, settings)
    val store =
        StateStore(
            gitHub,
            GitHubWriter(runner, settings),
            Linear(transport, settings[Setting.LINEAR_API_KEY], log),
            settings[Setting.DISPATCH_HOME].resolve("records.lock"),
        )
    private val observer =
        Observer(
            runner,
            settings,
            sessions,
            issueOf = { Answer.Missing("no command needs the issue") },
            recordedOf = { ticket, pull ->
                pullsOf(ticket, pull).flatMap { store.read(ticket, it) }.flatMap(TicketState::toRecordedState)
            },
        )

    fun observe(tickets: List<String>): Observed = observer.observe(tickets, Clock.System.now())

    fun pullsOf(ticket: String): Answer<List<Int>> =
        observe(listOf(ticket)).tickets.getValue(ticket).pull.flatMap { pullsOf(ticket, it) }

    fun pullsOf(ticket: String, current: ObservedPullRequest?): Answer<List<Int>> =
        gitHub.numbersOf(ticket).map { (it + listOfNotNull(current?.number)).distinct() }
}

private fun TicketState.toRecordedState(): Answer<RecordedState> {
    if (damaged.isNotEmpty()) return Answer.Missing("damaged record: ${damaged.joinToString(" ")}")
    return Answer.Known(
        RecordedState(
            attempts = attempt?.number ?: 0,
            reportedHead = reported?.head,
            isReportChecked = reported != null && reported.stage != ReportStage.DONE,
            confirmedHead = reported?.takeIf { it.stage == ReportStage.READY_TO_MERGE }?.head,
            parked = parked?.note,
            isHeld = isHeld,
            defects = reviews.map { it.defects },
            finishedBlockers = finishedBlockers,
        ),
    )
}
