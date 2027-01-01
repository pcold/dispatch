package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.decide.PullRequestAction as Action
import dev.pmcb.dispatch.decide.PullRequestCheck as Check
import dev.pmcb.dispatch.decide.PullRequestColumn as Pull
import dev.pmcb.dispatch.decide.TicketColumn as Ticket

private val reported = setOf(Ticket.DONE, Ticket.IN_REVIEW, Ticket.READY_TO_MERGE)
private val unqueued = reported + setOf(Ticket.WAITING, Ticket.STUCK, Ticket.PARKED, Ticket.SESSION_STARTING)
private val ended = unqueued - Ticket.WAITING - Ticket.SESSION_STARTING
internal val openPulls = setOf(Pull.DRAFT, Pull.READY)

internal val pullRequestTable: List<PullRequestRow> =
    listOf(
        row(Pull.MERGED, Action.MERGE, "PR #<pr> is merged"),
        row(Pull.UNREADABLE, Action.LEAVE, "could not read PR #<pr>; see dispatch.log"),
        row(Pull.OTHER_BRANCH, Action.WAIT, "PR #<pr> is not from the branch of the ticket"),
        row(Pull.CLOSED, Action.WAIT, "PR #<pr> is CLOSED"),
    ) + checks(Check.OTHER_HEAD..Check.RUNNING) +
        conflict("", Action.CONFLICT, "has merge conflicts") +
        conflict("/capped", Action.PARK, "has merge conflicts, and no round is left because <detail>") +
        checks(Check.COMMENTED..Check.CAPPED) +
        conflict("/again", Action.DRAFT, "still has merge conflicts after a conflict round at this head") +
        checks(Check.NO_CHECKS..Check.UNKNOWN) +
        pass(Pull.DRAFT, "*/MERGEABLE", Action.READY, "the ready check passed") +
        pass(Pull.DRAFT, "*", Action.WAIT, "GitHub has not checked PR #<pr> for merge conflicts yet") +
        pass(Pull.READY, "CLEAN/*", Action.CONFIRM, "PR #<pr> is ready to merge at <sha>") +
        pass(Pull.READY, "*", Action.WAIT, "the merge state of PR #<pr> is <detail>") +
        row(Pull.BRANCH_MERGED, Action.MERGE, "PR #<pr> is merged", unqueued) +
        row(Pull.BRANCH_OPEN, Action.DRAFT, "a resume is queued", setOf(Ticket.WAITING)) +
        row(Pull.BRANCH_OPEN, Action.DRAFT, "a resume is queued: <detail>", setOf(Ticket.RESUME_QUEUED)) +
        row(Pull.BRANCH_OPEN, Action.DRAFT, "a retry is queued", setOf(Ticket.RETRY_QUEUED)) +
        row(Pull.BRANCH_OPEN, Action.DRAFT, "a session is about to start", setOf(Ticket.SESSION_STARTING)) +
        row(Pull.BRANCH_OPEN, Action.DRAFT, "the ticket is about to be parked: <detail>", setOf(Ticket.PARKING)) +
        row(Pull.BRANCH_OPEN, Action.LEAVE, "", ended) +
        PullRequestRow(unqueued, setOf(Pull.BRANCH_NONE, Pull.BRANCH_UNKNOWN), Action.LEAVE, "")

private fun row(pull: Pull, action: Action, reason: String, tickets: Set<Ticket> = reported) =
    PullRequestRow(tickets, setOf(pull), action, reason)

private fun checks(range: ClosedRange<Check>) =
    Check.entries.filter { it in range }
        .mapNotNull { check -> check.action?.let { PullRequestRow(reported, openPulls, it, check.reason, check) } }

private fun conflict(round: String, action: Action, reason: String) =
    PullRequestRow(reported, openPulls, action, "PR #<pr> $reason", merge = "*/CONFLICTING$round")

private fun pass(pull: Pull, merge: String, action: Action, reason: String) =
    PullRequestRow(reported, setOf(pull), action, reason, Check.PASS, merge)
