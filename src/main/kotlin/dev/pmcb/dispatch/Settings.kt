package dev.pmcb.dispatch

internal val environmentSettings =
    listOf(Setting.HOME, Setting.LINEAR_API_KEY, Setting.DISPATCH_WEBHOOK_URL, Setting.DISPATCH_WEBHOOK_SECRET)

internal val machinePaths = listOf(Setting.REPO_DIR, Setting.DISPATCH_HOME, Setting.WORKTREE_ROOT)
internal val machineSettings = machinePaths + Setting.DISPATCH_WEBHOOK_URL + Setting.DISPATCH_WEBHOOK_SECRET

internal val projectSettings =
    listOf(
        Setting.AUTO_COMPACT_WINDOW, Setting.MODE, Setting.PROMPT_FILE, Setting.BUILD_LOCK, Setting.NOTIFY_CMD,
        Setting.FINDINGS_GATE, Setting.SLOT_DIR, Setting.MAX_JOBS, Setting.LOOP_SLEEP, Setting.STALL_TIMEOUT,
        Setting.JOB_BUDGET, Setting.PROGRESS_TIMEOUT, Setting.REVIEW_CAP, Setting.CI_CAP, Setting.MAX_TURNS,
        Setting.MACHINE_MAX_JOBS, Setting.RULE_AFTER_DEFECTS, Setting.RULE_AFTER_NITS, Setting.MAX_RESUMES,
        Setting.LINEAR_TEAM, Setting.DEFER_NITS, Setting.LOCAL_REVIEW, Setting.TICKET_TEMPLATE, Setting.GH_REPO,
        Setting.GATES, Setting.BASE_BRANCH, Setting.BRANCH_PREFIX, Setting.MODEL, Setting.PERMISSION_MODE,
        Setting.REVIEW_CONTRACT, Setting.HIGH_RISK_PATHS, Setting.REVIEW_CHECKS, Setting.FINDING_LABELS,
        Setting.PULL_LABEL, Setting.PULL_STATE, Setting.PULL_OWNER,
    )

internal class Settings(private val texts: Map<Setting<*>, String>) {
    operator fun <T> get(setting: Setting<T>): T = setting.read(texts[setting])

    operator fun contains(setting: Setting<*>): Boolean = setting in texts

    operator fun plus(entry: Pair<Setting<*>, String>): Settings = Settings(texts + entry)

    fun validate(setting: Setting<*>) {
        get(setting)
    }

    fun validateAsRequired(setting: Setting<*>) {
        setting.parse(textOf(setting))
    }

    fun textOf(setting: Setting<*>): String = texts[setting].orEmpty()
}
