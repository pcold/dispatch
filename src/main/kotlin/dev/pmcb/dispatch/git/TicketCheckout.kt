package dev.pmcb.dispatch.git

import java.nio.file.Path

internal data class Ticket(val id: String, val text: String?)

internal data class TicketCheckout(
    val folder: Path,
    val worktree: Worktree,
    val branch: String?,
    val localHead: String?,
    val originHead: String?,
    val unpushed: Int,
)

internal data class Registration(val path: String, val branch: String?, val head: String?)

internal sealed interface Worktree {
    data class Missing(val registration: Registration?) : Worktree

    data object Foreign : Worktree

    data class Damaged(val message: String) : Worktree

    data class Created(val branch: String?, val head: String?, val changes: List<String>) : Worktree
}

internal sealed interface Observation {
    data class Seen(val checkouts: Map<String, TicketCheckout>) : Observation
}
