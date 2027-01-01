package dev.pmcb.dispatch.observed

internal sealed interface TicketStatus {
    enum class Plain : TicketStatus { QUEUED, WAITING, DONE, IN_REVIEW, READY_TO_MERGE, MERGED, REMOVED }

    data class Running(val session: SessionRecord) : TicketStatus

    data class Stuck(val reason: String) : TicketStatus

    data class Parked(val reason: String) : TicketStatus
}
