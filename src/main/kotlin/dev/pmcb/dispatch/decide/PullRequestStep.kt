package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.events.TicketEvent
import dev.pmcb.dispatch.state.ReadyMark
import dev.pmcb.dispatch.state.RoundKind
import dev.pmcb.dispatch.state.StateRecord

internal sealed interface PullRequestStep {
    val mustSucceed: Boolean get() = true

    data class Save(val records: List<StateRecord>) : PullRequestStep

    data class MarkReady(val record: ReadyMark) : PullRequestStep

    data class Queue(val event: TicketEvent) : PullRequestStep

    data object WithdrawReady : PullRequestStep {
        override val mustSucceed: Boolean get() = false
    }

    data class StartRound(val kind: RoundKind, val head: String, val reason: String) : PullRequestStep
}
