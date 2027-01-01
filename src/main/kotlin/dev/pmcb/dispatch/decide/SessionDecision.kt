package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.decide.SessionAction.MakeDraft
import dev.pmcb.dispatch.decide.SessionAction.MarkStuck
import dev.pmcb.dispatch.decide.SessionAction.Park
import dev.pmcb.dispatch.decide.SessionAction.Resume
import dev.pmcb.dispatch.decide.SessionAction.SaveRecord
import dev.pmcb.dispatch.decide.SessionAction.StopProcesses
import dev.pmcb.dispatch.observed.RecordedState
import dev.pmcb.dispatch.observed.StopTimers
import dev.pmcb.dispatch.observed.TicketStatus
import dev.pmcb.dispatch.observed.seeing
import kotlin.time.Duration

internal fun decideSession(
    reading: SessionReading,
    recorded: RecordedState,
    clock: Duration,
    settings: Settings,
): List<SessionAction> {
    val (record, isRunning) = reading.session
    val processes = (listOf(record.pid).filter { isRunning } + reading.leftovers).distinct()
    return when {
        record.isDecided -> emptyList()
        reading.exitCode != null || processes.isEmpty() ->
            decideEnd(reading, recorded, settings) + SaveRecord(record.copy(isDecided = true))
        isRunning -> decideRunning(reading, processes, clock, settings)
        else -> listOf(StopProcesses(processes))
    }
}

internal fun decideRetry(status: TicketStatus, isHeld: Boolean, isQueued: Boolean): List<SessionAction> =
    if (status is TicketStatus.Stuck && isQueued && !isHeld) {
        listOf(MakeDraft("a retry is queued"), Resume(0, "it was stuck: ${status.reason}"))
    } else {
        emptyList()
    }

private fun decideRunning(
    reading: SessionReading,
    processes: List<Long>,
    clock: Duration,
    settings: Settings,
): List<SessionAction> {
    val record = reading.session.record
    val timers =
        StopTimers(
            budget = record.timers.budget.seeing("${record.attempt}", clock),
            output = record.timers.output.seeing("${reading.logSize}", clock),
            commit = reading.branchHead?.let { record.timers.commit.seeing(it, clock) } ?: record.timers.commit,
        )
    val stopReason = record.stopReason ?: timers.stopReason(knowsBranch = reading.branchHead != null, clock, settings)
    val next = record.copy(timers = timers, stopReason = stopReason)
    return listOfNotNull(
        SaveRecord(next).takeIf { next != record },
        StopProcesses(processes).takeIf { stopReason != null },
    )
}

private fun StopTimers.stopReason(knowsBranch: Boolean, clock: Duration, settings: Settings): String? {
    val jobBudget = settings[Setting.JOB_BUDGET]
    val stallTimeout = settings[Setting.STALL_TIMEOUT]
    val progressTimeout = settings[Setting.PROGRESS_TIMEOUT]
    return when {
        budget?.hasReached(jobBudget, clock) == true -> "over budget of ${jobBudget.inWholeSeconds} seconds"
        output?.hasReached(stallTimeout, clock) == true -> "no output for ${stallTimeout.inWholeSeconds} seconds"
        knowsBranch && commit?.hasReached(progressTimeout, clock) == true ->
            "no commits for ${progressTimeout.inWholeSeconds} seconds"
        else -> null
    }
}

private fun decideEnd(reading: SessionReading, recorded: RecordedState, settings: Settings): List<SessionAction> {
    val result = resultIn(reading.output)
    val record = reading.session.record
    val question = routineIn(result, settings[Setting.LINEAR_TEAM])
    val refusal =
        reading.refusedPush?.trim()?.ifEmpty { "of CI_CAP=${settings[Setting.CI_CAP]}" }
            ?.let { "a push was refused because $it" }
    val reason =
        record.stopReason
            ?: "exit code ${reading.exitCode ?: "unknown"} without a valid DISPATCH_RESULT"
    val outcome =
        parkFor(result, refusal, reading.reviewStop, recorded.finishedBlockers, settings[Setting.LINEAR_TEAM])
            ?: readyIn(result).takeIf { (reading.exitCode ?: 0) == 0 }
            ?: refusal?.let { Park(REVIEW_CAP, it) }
            ?: MarkStuck(result.removePrefix("stuck ")).takeIf { question == null && result.startsWith("stuck ") }
    val limit = settings[Setting.MAX_RESUMES]
    return when {
        outcome != null -> listOf(outcome)
        question == null -> resume(reason, record.resumes, limit)
        else -> {
            val ruling = question.decide(reading.routine, record.ticket, "origin/${settings[Setting.BASE_BRANCH]}")
            resume("its session reported ${question.code}", record.resumes, limit, ruling)
        }
    }
}

private fun parkFor(
    result: String,
    refusal: String?,
    reviewStop: String?,
    finishedBlockers: Set<String>,
    team: String,
): Park? {
    val rule = ruleIn(result, team)
    return when {
        refusal != null && "DEFECT" in refusal -> Park(REVIEW_CAP, refusal)
        rule == null || routineIn(result, team) != null -> null
        rule == REVIEW_CAP -> Park(rule, refusal ?: reviewStop.orEmpty())
        rule == AWAITING_HUMAN -> Park(rule, questionIn(result))
        rule.removePrefix(BLOCKED_BY) in finishedBlockers ->
            Park(AWAITING_HUMAN, "its session reported $rule again after it was resumed because that is finished")
        else -> Park(rule)
    }
}

private fun resume(reason: String, resumes: Int, limit: Long, ruling: Ruling = Ruling("")): List<SessionAction> =
    if (resumes >= limit) {
        listOf(MarkStuck("$reason, after $resumes resumes"))
    } else {
        listOfNotNull(
            MakeDraft("a resume is queued: $reason"),
            ruling.action,
            Resume(resumes + 1, reason, ruling.answer),
        )
    }
