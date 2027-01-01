package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.github.CheckResult
import dev.pmcb.dispatch.github.Findings
import dev.pmcb.dispatch.github.PersonComment
import dev.pmcb.dispatch.github.PullRequest
import dev.pmcb.dispatch.state.Round

internal val PersonComment.anchor: String get() = url.substringAfterLast('#')

internal data class Readiness(val check: PullRequestCheck, val detail: String = "")

internal fun readyCheck(
    pull: PullRequest,
    findings: Findings,
    head: String,
    reviewChecks: List<String>,
    lastRound: Round?,
): Readiness {
    val checks = pull.checks
    val verdict = findings.blockingVerdict?.let { "verdict BLOCK at ${it.commit}" }
    val open = findings.all.filter { it.blocks && !it.isAddressed }.map { "${it.severity} at ${it.place}" }
    val named = (open + listOfNotNull(verdict)).joinToString()
    val known = lastRound?.takeIf { it.head == head }?.commentAnchors.orEmpty()
    val (heard, asked) = findings.unanswered.partition { it.anchor in known }
    val (passed, others) = checks.newest.partition { it.result == CheckResult.PASSED }
    val isRunning = checks.runs.any { it.result == CheckResult.RUNNING }
    val failed = others.filter { it.result != CheckResult.NEUTRAL }.map { it.name }
    val missing = reviewChecks - passed.map { it.name }.toSet()
    val problem =
        listOfNotNull(
            Readiness(PullRequestCheck.OTHER_HEAD, pull.head).takeIf { pull.head != head },
            Readiness(PullRequestCheck.UNLISTED).takeIf { checks.commit != head },
            Readiness(PullRequestCheck.TOO_MANY).takeIf { !checks.isComplete },
            Readiness(PullRequestCheck.RUNNING).takeIf { isRunning },
            Readiness(PullRequestCheck.COMMENTED, sorted(asked.map { it.place })).takeIf { asked.isNotEmpty() },
            Readiness(PullRequestCheck.BLOCKED, named).takeIf { verdict != null },
            Readiness(PullRequestCheck.NO_CHECKS).takeIf { checks.newest.isEmpty() },
            Readiness(PullRequestCheck.UNADDRESSED, named).takeIf { open.isNotEmpty() },
            Readiness(PullRequestCheck.FAILED, sorted(failed)).takeIf { failed.isNotEmpty() },
            Readiness(PullRequestCheck.REVIEW_MISSING, missing.joinToString()).takeIf { missing.isNotEmpty() },
            Readiness(PullRequestCheck.THREADS, "${findings.openThreads}").takeIf { findings.openThreads > 0 },
            Readiness(PullRequestCheck.STILL_COMMENTED, sorted(heard.map { it.place })).takeIf { heard.isNotEmpty() },
            Readiness(PullRequestCheck.UNREAD_COMMENTS).takeIf { findings.hasUnread },
            Readiness(PullRequestCheck.LOST_FINDINGS).takeIf { findings.hasLostFindings },
        ).firstOrNull() ?: Readiness(PullRequestCheck.PASS)
    return problem.copy(detail = problem.detail.replace(controlCharacter, " "))
}

private fun sorted(names: List<String>) = names.distinct().sorted().joinToString()
