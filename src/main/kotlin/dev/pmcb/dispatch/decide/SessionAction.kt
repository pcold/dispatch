package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.observed.SessionRecord

internal sealed interface SessionAction : Action {
    data object PrepareWorktree : SessionAction

    data object StartSession : SessionAction

    data class SaveRecord(val record: SessionRecord) : SessionAction

    data class StopProcesses(val roots: List<Long>) : SessionAction

    data class MakeDraft(val reason: String) : SessionAction, PullRequestStep

    data class MarkDone(val pullRequest: Int, val head: String) : SessionAction, PullRequestStep

    data class Park(val rule: String, val detail: String = "") : SessionAction, PullRequestStep

    data class MarkStuck(val reason: String) : SessionAction

    data class ClosePullRequests(val numbers: List<Int>, val replacedBy: Int) : SessionAction

    data object MergeBase : SessionAction

    data class Resume(val resumes: Int, val reason: String, val answer: String = "") : SessionAction, PullRequestStep
}
