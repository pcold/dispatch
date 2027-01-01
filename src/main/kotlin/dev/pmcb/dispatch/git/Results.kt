package dev.pmcb.dispatch.git

import java.nio.file.Path

internal sealed interface PrepareResult

internal sealed interface MergeResult

internal sealed interface RemoveResult

internal enum class StuckReason { NO_TICKET_FILE, OTHER_DIRECTORY, NO_WORKTREE }

internal data class Ready(val branch: String, val folder: Path) : PrepareResult, MergeResult

internal data class Stuck(val reason: StuckReason, val detail: String = "") : PrepareResult, RemoveResult

internal data class Conflict(val files: List<String>) : MergeResult

internal data class TicketWaits(val message: String) : MergeResult

internal data class Removed(val keptBranch: String?) : RemoveResult

internal data class TemporaryFailure(val message: String) : Observation, PrepareResult, MergeResult, RemoveResult
