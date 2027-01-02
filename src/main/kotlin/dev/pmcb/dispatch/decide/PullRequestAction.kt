package dev.pmcb.dispatch.decide

internal val Enum<*>.text: String get() = name.lowercase().replace('_', '-')

internal enum class PullRequestAction { MERGE, LEAVE, WAIT, DRAFT, CONFLICT, PARK, ROUND, READY, CONFIRM }

internal enum class TicketColumn(val text: String) {
    DONE("done"),
    IN_REVIEW("in_review"),
    READY_TO_MERGE("ready_to_merge"),
    WAITING("waiting"),
    STUCK("stuck"),
    PARKED("parked"),
    SESSION_STARTING("session-starting"),
    RESUME_QUEUED("resume-queued"),
    RETRY_QUEUED("retry-queued"),
    PARKING("parking"),
}

internal enum class PullRequestColumn {
    MERGED,
    UNREADABLE,
    OTHER_BRANCH,
    CLOSED,
    DRAFT,
    READY,
    BRANCH_MERGED,
    BRANCH_OPEN,
    BRANCH_NONE,
    BRANCH_UNKNOWN,
}

internal data class PullRequestKey(
    val ticket: TicketColumn,
    val pull: PullRequestColumn,
    val check: PullRequestCheck? = null,
    val merge: String = "-",
)

internal data class PullRequestRow(
    val tickets: Set<TicketColumn>,
    val pulls: Set<PullRequestColumn>,
    val action: PullRequestAction,
    val reason: String,
    val check: PullRequestCheck? = null,
    val merge: String = "*",
) {
    fun matches(key: PullRequestKey): Boolean =
        key.ticket in tickets && key.pull in pulls && (check == null || check == key.check) &&
            Regex(merge.replace("*", ".*")).matches(key.merge)
}

internal fun actFor(key: PullRequestKey, number: Int, head: String, detail: String = ""): PullRequestDecision.Act {
    val row = pullRequestTable.find { it.matches(key) }
    val names = listOf(key.ticket.text, key.pull.text, key.check?.text ?: "-", key.merge).joinToString(" ")
    return PullRequestDecision.Act(
        row?.action ?: PullRequestAction.LEAVE,
        row?.reason.orEmpty().replace("<pr>", "$number").replace("<sha>", head).replaceFirst("<detail>", detail),
        undeclared = "undeclared pull request action: $names".takeIf { row == null },
    )
}
