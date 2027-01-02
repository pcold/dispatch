package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.events.TicketEvent
import dev.pmcb.dispatch.state.ReadyMark
import dev.pmcb.dispatch.state.Round
import dev.pmcb.dispatch.state.StateRecord

internal sealed interface PullRequestStep : Action {
    data class Save(val records: List<StateRecord>) : PullRequestStep

    data class MarkReady(val record: ReadyMark) : PullRequestStep

    data class Queue(val event: TicketEvent) : PullRequestStep

    data object WithdrawReady : PullRequestStep {
        override val mustSucceed: Boolean get() = false
    }

    data object PushBranch : PullRequestStep

    data class OpenDraft(val title: String, val body: String) : PullRequestStep {
        override val mustSucceed: Boolean get() = false
    }

    data object ResetPushes : PullRequestStep

    data class StartRound(val round: Round, val reason: String, val tasks: List<String>) : PullRequestStep
}
