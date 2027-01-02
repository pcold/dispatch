package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.observed.ObservedSession

internal data class SessionReading(
    val session: ObservedSession,
    val leftovers: List<Long>,
    val logSize: Long,
    val branchHead: String?,
    val exitCode: Int?,
    val output: String,
    val begunSession: String?,
    val refusedPush: String?,
    val reviewStop: String?,
    val routine: RoutineFacts,
)
