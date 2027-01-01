package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.decide.SessionAction.ClosePullRequests
import dev.pmcb.dispatch.decide.SessionAction.MergeBase
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.Answer.Known
import dev.pmcb.dispatch.github.ListedPullRequest

private const val NAMED_FILES = 10

internal enum class RoutineQuestion(val code: String, val rule: String) {
    SUPERSEDED_PR(
        "superseded-pr",
        "an older pull request of this ticket is open. The engine closes those that are older than the open pull " +
            "request of your branch, and never a newer one. Do not close any yourself",
    ),
    BASE_BROKEN(
        "base-broken",
        "the gate also fails on the base branch itself. The engine merges the base branch into your branch, and you " +
            "run the gate again",
    ),
}

internal val routineRules: String = RoutineQuestion.entries.joinToString("\n") { "- ${it.code}: ${it.rule}" }

internal data class RoutineFacts(val pulls: Answer<TicketPulls>, val baseMerge: Answer<BaseMerge>)

internal data class TicketPulls(val own: Int?, val open: List<ListedPullRequest>)

internal data class BaseMerge(val incoming: List<String>, val unsaved: List<String>)

internal data class Ruling(val answer: String, val action: SessionAction? = null)

internal fun RoutineQuestion.decide(facts: RoutineFacts, ticket: String, base: String): Ruling =
    when (this) {
        RoutineQuestion.SUPERSEDED_PR -> closeOlder(facts.pulls, ticket)
        RoutineQuestion.BASE_BROKEN -> mergeBase(facts.baseMerge, base)
    }

private fun closeOlder(answer: Answer<TicketPulls>, ticket: String): Ruling {
    val pulls =
        when (answer) {
            is Known -> answer.value
            is Answer.Missing ->
                return Ruling(
                    "The engine closed nothing, because it cannot read the pull requests: ${answer.reason}. Report " +
                        "${RoutineQuestion.SUPERSEDED_PR.code} again to retry.",
                )
        }
    val own =
        pulls.open.find { it.number == pulls.own }
            ?: return Ruling(
                "The engine closed nothing, because your branch has no open pull request. Open a draft from it, and " +
                    "then report ${RoutineQuestion.SUPERSEDED_PR.code} again.",
            )
    val older =
        pulls.open.filter { it.number < own.number && it.base == own.base && it.isOf(ticket) }
            .map { it.number }.sorted()
    return if (older.isEmpty()) {
        Ruling(
            "No open pull request of this ticket for ${own.base} is older than #${own.number}. Leave the others open " +
                "and go on.",
        )
    } else {
        Ruling(
            "The engine closed ${older.joinToString { "#$it" }}, which #${own.number} replaces. If one of " +
                "these is still open, that failed, so report ${RoutineQuestion.SUPERSEDED_PR.code} again. Leave the " +
                "others open and go on.",
            ClosePullRequests(older, own.number),
        )
    }
}

private fun mergeBase(answer: Answer<BaseMerge>, base: String): Ruling {
    val byHand = "merge $base yourself. Never rebase."
    val merge =
        when (answer) {
            is Known -> answer.value
            is Answer.Missing ->
                return Ruling(
                    "The engine did not merge $base, because it cannot check the worktree: ${answer.reason}. " +
                        "So $byHand",
                )
        }
    val endangered = merge.unsaved.filter { file -> merge.incoming.any(file::isInPlaceOf) }
    return when {
        merge.incoming.isEmpty() ->
            Ruling(
                "Your branch already has every change of $base. Run the gate again. If it still fails on $base " +
                    "itself, report $AWAITING_HUMAN with what a person must repair.",
            )
        endangered.isNotEmpty() ->
            Ruling(
                "The engine did not merge $base, because that can overwrite files that are in no commit, such as " +
                    "${endangered.take(NAMED_FILES).joinToString()}. Keep their content safe, and then $byHand",
            )
        else ->
            Ruling(
                "The engine merged $base into your branch. Run the gate again. If your branch does not have the " +
                    "merge, it had conflicts or git refused it. Then $byHand",
                MergeBase,
            )
    }
}

private fun String.isInPlaceOf(other: String): Boolean {
    val path = "${trimEnd('/')}/"
    val otherPath = "${other.trimEnd('/')}/"
    return path.startsWith(otherPath, ignoreCase = true) || otherPath.startsWith(path, ignoreCase = true)
}
