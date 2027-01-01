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
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.state.RoundKind
import dev.pmcb.dispatch.state.StateRecord
import dev.pmcb.dispatch.state.TicketState
import dev.pmcb.dispatch.decide.PullRequestCheck as Check

private val beforeLocalReview = setOf(Check.OTHER_HEAD, Check.BLOCKED, Check.COMMENTED)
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
)

internal sealed interface PullRequestDecision {
    data class Act(
        val action: PullRequestAction,
        val reason: String,
        val capReset: List<StateRecord> = emptyList(),
        val undeclared: String? = null,
    ) : PullRequestDecision

    enum class Read : PullRequestDecision { DIFF, FINDINGS_GATE }
}

internal fun decidePullRequest(input: PullRequestReading, state: TicketState, settings: Settings): PullRequestDecision {
    val pull = input.pull.orNull()
    val column = columnOf(pull, input.branch)
    return if (pull == null || column !in openPulls) {
        actFor(PullRequestKey(input.ticket, column), input.number, input.head)
    } else {
        OpenPullRequest(input, pull, state, settings).decide(column)
    }
}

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
    private val head = input.head
    private val observed = ObservedPullRequest(input.number, pull)
    private val isConflicting = pull.mergeable == Mergeable.CONFLICTING
    private val findings = Findings(pull, settings[Setting.FINDING_LABELS], defersNits = settings[Setting.DEFER_NITS])
    private val lastRound = state.rounds.lastOrNull()
    private val checked =
        readyCheck(pull, findings, head, settings[Setting.REVIEW_CHECKS], lastRound)
            .let { if (it.check !in beforeLocalReview && isUnreviewed()) Readiness(Check.UNREVIEWED) else it }
    private val hasNewComment =
        checked.check == Check.COMMENTED &&
            findings.unanswered.any { it.anchor !in lastRound?.commentAnchors.orEmpty() }
    private val capReset = if (hasNewComment) restartReviews(observed, state) else emptyList()
    private val cap = noRoundReason()

    fun decide(column: PullRequestColumn): PullRequestDecision {
        val readiness = withEdgeCases(afterRound()) ?: return PullRequestDecision.Read.DIFF
        val isGated = readiness.check == Check.PASS && settings[Setting.FINDINGS_GATE] != null
        if (isGated && input.gate == null) return PullRequestDecision.Read.FINDINGS_GATE
        val check = if (isGated) gateResults[input.gate?.exitCode] ?: Check.FINDINGS_UNKNOWN else readiness.check
        val (round, detail) =
            when {
                isConflicting && state.hadRound(RoundKind.CONFLICT, head) -> "/again" to readiness.detail
                isConflicting && cap != null -> "/capped" to if (check == Check.OTHER_HEAD) readiness.detail else cap
                else -> "" to if (check == Check.PASS) pull.mergeState else readiness.detail
            }
        val key = PullRequestKey(input.ticket, column, check, "${pull.mergeState}/${pull.mergeable}$round")
        return actFor(key, input.number, head, detail).copy(capReset = capReset)
    }

    private fun isUnreviewed(): Boolean {
        val local = (state.pastReviews + state.reviews).filter { it.ci == null }
        val hasStarted = input.hasReviewStarted || local.isNotEmpty()
        return settings[Setting.LOCAL_REVIEW] != null && hasStarted && local.none { it.head == head && it.defects == 0 }
    }

    private fun noRoundReason(): String? {
        val pushes = if (capReset.isEmpty()) input.pushes else 0
        val reviews = decideReviews(capReset.fold(state, TicketState::plus), observed, settings[Setting.REVIEW_CAP])
        return "of CI_CAP=${settings[Setting.CI_CAP]}".takeIf { pushes >= settings[Setting.CI_CAP] }
            ?: (reviews as? ReviewDecision.Park)?.detail
    }

    private fun afterRound(): Readiness {
        val still = afterFixRound[checked.check]?.takeIf { state.hadRound(RoundKind.FIX, head) }
        val needsRound = checked.check.action == PullRequestAction.ROUND
        return when {
            still != null -> checked.copy(check = still)
            needsRound && cap != null -> Readiness(Check.CAPPED, "$cap: ${checked.detail}")
            else -> checked
        }
    }

    private fun withEdgeCases(readiness: Readiness): Readiness? {
        val isAsked = state.attempt?.isAskedForEdgeCases == true
        val isNext = readiness.check == Check.PASS && !isConflicting && isAsked
        return if (isNext) edgeCaseCheck(pull.descriptionHtml, input.added) else readiness
    }
}
