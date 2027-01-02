package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.github.CheckResult
import dev.pmcb.dispatch.github.Findings
import dev.pmcb.dispatch.github.PullRequest
import dev.pmcb.dispatch.state.Round
import dev.pmcb.dispatch.decide.PullRequestCheck as Check

internal data class Readiness(val check: Check, val detail: String = "")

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
    val known = lastRound?.takeIf { it.head == head }?.comments.orEmpty()
    val (heard, asked) = findings.unanswered.partition { it.anchor in known }
    val (passed, others) = checks.newest.partition { it.result == CheckResult.PASSED }
    val failed = others.filter { it.result != CheckResult.NEUTRAL }.map { it.name }
    val missing = reviewChecks - passed.map { it.name }.toSet()
    return listOfNotNull(
        Readiness(Check.OTHER_HEAD, pull.head).takeIf { pull.head != head },
        Readiness(Check.UNLISTED).takeIf { checks.commit != head },
        Readiness(Check.TOO_MANY).takeIf { !checks.isComplete },
        Readiness(Check.RUNNING).takeIf { checks.runs.any { run -> run.result == CheckResult.RUNNING } },
        Readiness(Check.COMMENTED, sorted(asked.map { it.place })).takeIf { asked.isNotEmpty() },
        Readiness(Check.BLOCKED, named).takeIf { verdict != null },
        Readiness(Check.NO_CHECKS).takeIf { checks.newest.isEmpty() },
        Readiness(Check.UNADDRESSED, named).takeIf { open.isNotEmpty() },
        Readiness(Check.FAILED, sorted(failed)).takeIf { failed.isNotEmpty() },
        Readiness(Check.REVIEW_MISSING, missing.joinToString()).takeIf { missing.isNotEmpty() },
        Readiness(Check.THREADS, "${findings.openThreads}").takeIf { findings.openThreads > 0 },
        Readiness(Check.STILL_COMMENTED, sorted(heard.map { it.place })).takeIf { heard.isNotEmpty() },
        Readiness(Check.UNREAD_COMMENTS).takeIf { findings.hasUnread },
        Readiness(Check.LOST_FINDINGS).takeIf { findings.hasLostFindings },
    ).firstOrNull()?.let { it.copy(detail = it.detail.replace(controlCharacter, " ")) } ?: Readiness(Check.PASS)
}

private fun sorted(names: List<String>) = names.distinct().sorted().joinToString()
