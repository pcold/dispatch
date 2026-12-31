package dev.pmcb.dispatch

internal typealias Values = Map<Key, String>

internal enum class Source { ENVIRONMENT, MACHINE_FILE, PROJECT_FILE }

internal enum class Key(
    val default: String? = null,
    val keepsEmpty: Boolean = false,
    val source: Source = Source.PROJECT_FILE,
) {
    HOME(source = Source.ENVIRONMENT),
    LINEAR_API_KEY(source = Source.ENVIRONMENT),
    REPO_DIR(source = Source.MACHINE_FILE),
    DISPATCH_HOME(source = Source.MACHINE_FILE),
    WORKTREE_ROOT(source = Source.MACHINE_FILE),
    DISPATCH_WEBHOOK_URL(source = Source.MACHINE_FILE),
    DISPATCH_WEBHOOK_SECRET(source = Source.MACHINE_FILE),
    LINEAR_TEAM,
    GH_REPO,
    PROMPT_FILE,
    GATES,
    LOCAL_REVIEW,
    BASE_BRANCH("main"),
    BRANCH_PREFIX("dispatch"),
    MAX_JOBS("1"),
    SLOT_DIR,
    MACHINE_MAX_JOBS,
    MODEL("opus"),
    MODE("/poteto-mode", keepsEmpty = true),
    PERMISSION_MODE("bypassPermissions"),
    BUILD_LOCK,
    LOOP_SLEEP("30"),
    STALL_TIMEOUT("1800"),
    PROGRESS_TIMEOUT("2400"),
    JOB_BUDGET("3600"),
    MAX_TURNS,
    AUTO_COMPACT_WINDOW("200000", keepsEmpty = true),
    MAX_RESUMES("2"),
    REVIEW_CAP("5"),
    CI_CAP("10"),
    REVIEW_CONTRACT(".github/review-contract.md"),
    HIGH_RISK_PATHS(
        "**/migration/** **/migrations/** **/auth/** **/authentication/** **/authorization/** **/crypto/** " +
            "**/security/** **/*.tf .github/actions/** .github/workflows/**",
        keepsEmpty = true,
    ),
    REVIEW_CHECKS,
    FINDING_LABELS("DEFECT\nNEEDS JUSTIFICATION"),
    DEFER_NITS,
    RULE_AFTER_DEFECTS("2"),
    RULE_AFTER_NITS("3"),
    PULL_LABEL,
    PULL_STATE("Todo"),
    PULL_OWNER,
    TICKET_TEMPLATE("@@TITLE@@\n\n@@DESCRIPTION@@"),
    FINDINGS_GATE,
    NOTIFY_CMD,
}
