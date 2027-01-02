package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.decide.PullRequestAction as Action

internal enum class PullRequestCheck(val action: Action?, val reason: String) {
    OTHER_HEAD(Action.DRAFT, "the head is <detail>, not the reported <sha>"),
    UNREVIEWED(Action.DRAFT, "the local review has not passed at <sha>"),
    UNLISTED(Action.WAIT, "GitHub does not list the checks of the head yet"),
    TOO_MANY(Action.WAIT, "more than 100 checks at the head, which the engine cannot read"),
    RUNNING(Action.WAIT, "checks are still running"),
    COMMENTED(Action.ROUND, "unanswered comments of a person: <detail>"),
    BLOCKED(Action.ROUND, "unaddressed review findings: <detail>"),
    STILL_BLOCKED(Action.PARK, "the review verdict is BLOCK after a fix round at this head: <detail>"),
    CAPPED(Action.PARK, "no fix round is left because <detail>"),
    NO_CHECKS(Action.DRAFT, "no check has run at the head"),
    UNADDRESSED(Action.ROUND, "unaddressed review findings: <detail>"),
    STILL_UNADDRESSED(Action.DRAFT, "review findings are still open after a fix round at this head: <detail>"),
    FAILED(Action.DRAFT, "failed checks: <detail>"),
    REVIEW_MISSING(Action.DRAFT, "review checks without a success at the head: <detail>"),
    THREADS(Action.DRAFT, "unresolved review threads: <detail>"),
    STILL_COMMENTED(Action.DRAFT, "comments of a person are unanswered after a fix round at this head: <detail>"),
    UNREAD_COMMENTS(Action.WAIT, "more than 100 comments or reviews, which the engine cannot read"),
    LOST_FINDINGS(Action.WAIT, "the AI review counts findings, but the engine finds none in its comments"),
    EDGE_CASES(Action.DRAFT, "the edge-case table is not complete: <detail>"),
    EDGE_CASES_UNKNOWN(Action.WAIT, "could not read the diff of PR #<pr>; see dispatch.log"),
    FINDINGS(Action.DRAFT, "the findings gate reports open findings"),
    FINDINGS_UNKNOWN(Action.WAIT, "the findings gate gave no answer"),
    UNKNOWN(Action.WAIT, "could not read the checks of PR #<pr>"),
    PASS(action = null, reason = ""),
}
