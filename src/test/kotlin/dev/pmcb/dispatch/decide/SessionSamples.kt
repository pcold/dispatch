package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.github.Answer.Known
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.observed.ObservedSession
import dev.pmcb.dispatch.observed.RecordedState
import dev.pmcb.dispatch.observed.SessionRecord
import dev.pmcb.dispatch.observed.record
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal val limits =
    mapOf<Setting<*>, String>(
        Setting.LINEAR_TEAM to "ABC",
        Setting.JOB_BUDGET to "300",
        Setting.PROGRESS_TIMEOUT to "200",
        Setting.STALL_TIMEOUT to "100",
        Setting.CI_CAP to "4",
    )

private val noFacts = RoutineFacts(Known(TicketPulls(null, emptyList())), Known(BaseMerge(emptyList(), emptyList())))

internal fun living(
    record: SessionRecord = record(),
    logSize: Long = 0,
    branchHead: String? = HEAD,
    leftovers: List<Long> = emptyList(),
) = SessionReading(
    ObservedSession(record, isRunning = true),
    leftovers,
    logSize,
    branchHead,
    exitCode = null,
    output = "",
    begunSession = null,
    refusedPush = null,
    reviewStop = null,
    noFacts,
)

internal fun ended(
    output: String = "",
    exitCode: Int? = 0,
    refusedPush: String? = null,
    reviewStop: String? = null,
    record: SessionRecord = record(),
    routine: RoutineFacts = noFacts,
) = SessionReading(
    ObservedSession(record, isRunning = false),
    leftovers = emptyList(),
    logSize = 0,
    HEAD,
    exitCode,
    output,
    begunSession = null,
    refusedPush,
    reviewStop,
    routine,
)

internal fun decide(
    reading: SessionReading,
    recorded: RecordedState = RecordedState(),
    clock: Duration = 1_000.seconds,
    settings: Settings = Settings(limits),
): List<SessionAction> = decideSession(reading, recorded, clock, settings)
