package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.decide.PullRequestStep.ResetPushes
import dev.pmcb.dispatch.decide.PullRequestStep.Save
import dev.pmcb.dispatch.decide.SessionAction.Resume
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.Findings
import dev.pmcb.dispatch.github.PullRequestState
import dev.pmcb.dispatch.observed.ObservedPullRequest
import dev.pmcb.dispatch.state.ParkInput
import dev.pmcb.dispatch.state.Round
import dev.pmcb.dispatch.state.RoundKind
import dev.pmcb.dispatch.state.TicketState
import dev.pmcb.dispatch.state.Unparked
import kotlin.time.Instant

private val mergeTask =
    """
    - The pull request has merge conflicts with <base>. If GitHub reports none any more, skip this item. Otherwise:
      - Do not wait for checks first. None is running, and CI may not start while there is a conflict.
      - Run "git fetch origin" and "git merge origin/<base>". Never rebase, and never force-push.
      - Resolve each conflict only with what <base> and the branch already have, if that is enough. Commit the merge
        without any other change. Fixes for findings and failed checks go into commits of their own after it.
      - Then run this, and push once when it passes: <gates>
      - Wait for the checks at the new head. Ask for a new review only if the last verdict was not carried to that head.
    """.trimIndent()

internal fun nextRound(kind: RoundKind, head: String, findings: Findings, state: TicketState): Round {
    val isBlocked = findings.blockingVerdict != null || findings.all.any { it.blocks && !it.isAddressed }
    return Round(
        head,
        kind,
        number = (state.rounds.filter { it.of == kind }.maxOfOrNull { it.number } ?: 0) + 1,
        isForCommentsOnly = kind == RoundKind.FIX && !isBlocked,
        comments = findings.unanswered.map { it.anchor },
    )
}

internal fun roundTasks(kind: RoundKind, findings: Findings, settings: Settings): List<String> {
    val open =
        findings.all.filterNot { it.isAddressed }.map { "- ${it.severity} at ${it.place}: ${it.url}" } +
            findings.unanswered.map { "- comment of a person (${it.place}): ${it.url}" } +
            listOfNotNull(findings.blockingVerdict).map {
                "- verdict BLOCK at ${it.commit}, which only a new commit or a new review can change: ${it.url}"
            }
    val merge =
        mergeTask.replace("<base>", settings[Setting.BASE_BRANCH]).replace("<gates>", settings[Setting.GATES])
    return listOf(merge).filter { kind == RoundKind.CONFLICT } + open.map { it.replace(controlCharacter, " ") }
}

internal fun decideUnpark(
    pull: ObservedPullRequest,
    state: TicketState,
    lastPush: Answer<Instant?>? = null,
): PullRequestPlan {
    val inputs = state.parked?.inputs
    val newest = pull.content.lastPersonComment
    val isNewer = inputs != null && newest != null && (inputs.comment == null || newest > inputs.comment)
    val isNew = isNewer && pull.content.state == PullRequestState.OPEN
    val input = state.queuedUnpark?.input ?: ParkInput.COMMENTS.takeIf { isNew }
    if (input == null || pull.content.isFork || pull.content.state == PullRequestState.MERGED) {
        return PullRequestPlan.Steps(emptyList(), "")
    }
    val change = "a change: ${input.text}"
    val reason = "no longer parked, because of $change"
    val reset = reviewsAfterInput(pull, state)
    return planDraft(pull, state, lastPush, "a resume is queued: $change") { drafted ->
        val before = listOfNotNull(ResetPushes.takeIf { isNew && reset.isNotEmpty() }) + drafted
        val save = Save(reset + Unparked(pull.content.head, input)).takeIf { isNew }
        PullRequestPlan.Steps(before + listOfNotNull(save, Resume(0, reason).takeIf { !state.isHeld }), reason)
    }
}
