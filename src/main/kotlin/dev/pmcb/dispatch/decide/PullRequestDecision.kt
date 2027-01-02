package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.Findings
import dev.pmcb.dispatch.github.Mergeable
import dev.pmcb.dispatch.github.PullRequest
import dev.pmcb.dispatch.github.PullRequestState
import dev.pmcb.dispatch.github.orNull
import dev.pmcb.dispatch.observed.ObservedPullRequest
import dev.pmcb.dispatch.observed.Sessions
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.state.RoundKind
import dev.pmcb.dispatch.state.StateRecord
import dev.pmcb.dispatch.state.TicketState
import kotlin.time.Instant
import dev.pmcb.dispatch.decide.PullRequestCheck as Check

private val beforeLocalReview = setOf(Check.OTHER_HEAD, Check.BLOCKED, Check.COMMENTED)
private val refusing = setOf(Check.BLOCKED, Check.COMMENTED)
private val afterFixRound = mapOf(Check.UNADDRESSED to Check.STILL_UNADDRESSED, Check.BLOCKED to Check.STILL_BLOCKED)
private val gateResults = mapOf(0 to Check.PASS, 1 to Check.FINDINGS)

internal data class PullRequestReading(
    val ticket: TicketColumn,
    val number: Int,
    val head: String,
    val branch: String,
    val pull: Answer<PullRequest>,
    val pushes: Int,
    val hasReviewStarted: Boolean,
    val added: Answer<String>? = null,
    val gate: Outcome? = null,
    val lastPush: Answer<Instant?>? = null,
    val start: RoundStart? = null,
)

internal data class RoundStart(
    val sessions: Answer<Sessions>,
    val openBlocker: String? = null,
    val canceledBlocker: String? = null,
)

internal sealed interface PullRequestDecision {
    data class Act(
        val action: PullRequestAction,
        val reason: String,
        val capReset: List<StateRecord> = emptyList(),
        val undeclared: String? = null,
    ) : PullRequestDecision

    enum class Read : PullRequestDecision, PullRequestPlan { DIFF, FINDINGS_GATE, LAST_PUSH, ROUND_START }
}

internal fun decidePullRequest(input: PullRequestReading, state: TicketState, settings: Settings): PullRequestDecision {
    val pull = input.pull.orNull()
    val column = columnOf(pull, input.branch)
    return pull?.takeIf { column in openPulls }?.let { OpenPullRequest(input, it, state, settings).decide(column) }
        ?: actFor(PullRequestKey(input.ticket, column), input.number, input.head)
}

internal fun decideRefusal(
    input: PullRequestReading,
    pull: PullRequest,
    state: TicketState,
    settings: Settings,
): PullRequestDecision.Act? {
    val atHead = input.copy(ticket = TicketColumn.DONE, head = pull.head)
    val open = pull.takeIf { columnOf(it, input.branch) in openPulls }
    return open?.let { OpenPullRequest(atHead, it, state, settings).refusal() }
}

internal fun findingsOf(pull: PullRequest, settings: Settings) =
    Findings(pull, settings[Setting.FINDING_LABELS], defersNits = settings[Setting.DEFER_NITS])

private fun columnOf(pull: PullRequest?, branch: String) =
    when {
        pull == null -> PullRequestColumn.UNREADABLE
        pull.isFork || pull.branch != branch -> PullRequestColumn.OTHER_BRANCH
        pull.state == PullRequestState.MERGED -> PullRequestColumn.MERGED
        pull.state == PullRequestState.CLOSED -> PullRequestColumn.CLOSED
        pull.isDraft -> PullRequestColumn.DRAFT
        else -> PullRequestColumn.READY
    }

private class OpenPullRequest(
    private val input: PullRequestReading,
    private val pull: PullRequest,
    private val state: TicketState,
    private val settings: Settings,
) {
    private val observed = ObservedPullRequest(input.number, pull)
    private val isConflicting = pull.mergeable == Mergeable.CONFLICTING
    private val findings = findingsOf(pull, settings)
    private val lastRound = state.rounds.lastOrNull()
    private val checked =
        readyCheck(pull, findings, input.head, settings[Setting.REVIEW_CHECKS], lastRound)
            .let { if (it.check !in beforeLocalReview && isUnreviewed()) Readiness(Check.UNREVIEWED) else it }
    private val hasNewComment =
        checked.check == Check.COMMENTED && findings.unanswered.any { it.anchor !in lastRound?.comments.orEmpty() }
    private val capReset = if (hasNewComment) restartReviews(observed, state) else emptyList()
    private val cap = noRoundReason()

    fun decide(column: PullRequestColumn): PullRequestDecision {
        val readiness = afterRound() ?: return PullRequestDecision.Read.DIFF
        val isGated = readiness.check == Check.PASS && settings[Setting.FINDINGS_GATE] != null
        if (isGated && input.gate == null) return PullRequestDecision.Read.FINDINGS_GATE
        val check = if (isGated) gateResults[input.gate?.exitCode] ?: Check.FINDINGS_UNKNOWN else readiness.check
        val (round, detail) =
            when {
                isConflicting && state.hadRound(RoundKind.CONFLICT, input.head) -> "/again" to readiness.detail
                isConflicting && cap != null -> "/capped" to if (check == Check.OTHER_HEAD) readiness.detail else cap
                else -> "" to if (check == Check.PASS) pull.mergeState else readiness.detail
            }
        val key = PullRequestKey(input.ticket, column, check, "${pull.mergeState}/${pull.mergeable}$round")
        return actFor(key, input.number, input.head, detail).copy(capReset = capReset)
    }

    fun refusal(): PullRequestDecision.Act? =
        if (checked.check in refusing) decide(PullRequestColumn.DRAFT) as? PullRequestDecision.Act else null

    private fun isUnreviewed(): Boolean {
        val local = (state.pastReviews + state.reviews).filter { it.ci == null }
        val isDue = settings[Setting.LOCAL_REVIEW] != null && (input.hasReviewStarted || local.isNotEmpty())
        return isDue && local.none { it.head == input.head && it.defects == 0 }
    }

    private fun noRoundReason(): String? {
        val pushes = if (capReset.isEmpty()) input.pushes else 0
        val reviews = decideReviews(capReset.fold(state, TicketState::plus), observed, settings[Setting.REVIEW_CAP])
        return "of CI_CAP=${settings[Setting.CI_CAP]}".takeIf { pushes >= settings[Setting.CI_CAP] }
            ?: (reviews as? ReviewDecision.Park)?.detail
    }

    private fun afterRound(): Readiness? {
        val still = afterFixRound[checked.check]?.takeIf { state.hadRound(RoundKind.FIX, input.head) }
        val reason = cap?.takeIf { checked.check.action == PullRequestAction.ROUND }
        val capped = reason?.let { Readiness(Check.CAPPED, "$it: ${checked.detail}") }
        val settled = still?.let { checked.copy(check = it) } ?: capped ?: checked
        val isNext = settled.check == Check.PASS && !isConflicting && state.attempt?.isAskedForEdgeCases == true
        return if (isNext) edgeCaseCheck(pull.descriptionHtml, input.added) else settled
    }
}
