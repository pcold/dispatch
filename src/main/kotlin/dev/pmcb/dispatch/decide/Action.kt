package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.events.TicketEvent

internal sealed interface Action {
    val mustSucceed: Boolean get() = true
}

internal sealed interface ReportAction : Action {
    override val mustSucceed: Boolean get() = false

    data object ShowState : ReportAction

    data object MoveIssue : ReportAction

    data class Notify(val event: TicketEvent) : ReportAction
}
