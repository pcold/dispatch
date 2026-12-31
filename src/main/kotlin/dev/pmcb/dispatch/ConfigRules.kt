package dev.pmcb.dispatch

import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isExecutable
import kotlin.io.path.isReadable

private val required = listOf(Setting.LINEAR_TEAM, Setting.GH_REPO, Setting.PROMPT_FILE, Setting.GATES)

internal fun isPathThat(text: String, accepts: (Path) -> Boolean): Boolean =
    Path.of(text).let { accepts(it) && (!text.endsWith("/") || it.isDirectory()) }

internal fun configOf(settings: Settings, command: String): Config {
    check(settings, command)
    if (command !in setOf("run", "once")) return typed(settings, webhook = null)
    val config = typed(settings, webhookOf(settings))
    if (config.pullLabel != null && config.linearApiKey == null) {
        refuse("PULL_LABEL needs LINEAR_API_KEY in the environment")
    }
    return config
}

private fun check(settings: Settings, command: String) {
    required.find { settings.textOf(it).isEmpty() }?.let { refuse("config: ${it.name} is required") }
    if (Setting.LOCAL_REVIEW !in settings) {
        refuse("config: LOCAL_REVIEW is required. Set it to \"\" to turn the local review off")
    }
    val hasSlots = settings.textOf(Setting.SLOT_DIR).isNotEmpty()
    projectSettings.filter { it != Setting.MACHINE_MAX_JOBS || hasSlots }.forEach { settings[it] }
    val gate = settings.textOf(Setting.FINDINGS_GATE)
    if (gate.isNotEmpty() && !isPathThat(gate, Path::isExecutable)) refuse("config: FINDINGS_GATE is not executable")
    val promptFile = settings.textOf(Setting.PROMPT_FILE)
    if (command != "install" && !isPathThat(promptFile, Path::isReadable)) {
        refuse("config: cannot read PROMPT_FILE $promptFile")
    }
}

private fun typed(settings: Settings, webhook: Webhook?) =
    Config(
        repository = settings[Setting.REPO_DIR],
        home = settings[Setting.DISPATCH_HOME],
        worktrees = settings[Setting.WORKTREE_ROOT],
        linearTeam = settings[Setting.LINEAR_TEAM],
        githubRepository = settings[Setting.GH_REPO],
        promptFile = settings[Setting.PROMPT_FILE],
        gates = settings[Setting.GATES],
        localReview = settings[Setting.LOCAL_REVIEW],
        baseBranch = settings[Setting.BASE_BRANCH],
        branchPrefix = settings[Setting.BRANCH_PREFIX],
        maxJobs = settings[Setting.MAX_JOBS],
        slots = settings[Setting.SLOT_DIR]?.let { SlotLimit(it, settings[Setting.MACHINE_MAX_JOBS]) },
        model = settings[Setting.MODEL],
        mode = settings[Setting.MODE],
        permissionMode = settings[Setting.PERMISSION_MODE],
        buildLock = settings[Setting.BUILD_LOCK],
        loopSleep = settings[Setting.LOOP_SLEEP],
        stallTimeout = settings[Setting.STALL_TIMEOUT],
        progressTimeout = settings[Setting.PROGRESS_TIMEOUT],
        jobBudget = settings[Setting.JOB_BUDGET],
        maxTurns = settings[Setting.MAX_TURNS],
        autoCompactWindow = settings[Setting.AUTO_COMPACT_WINDOW],
        maxResumes = settings[Setting.MAX_RESUMES],
        reviewCap = settings[Setting.REVIEW_CAP],
        ciCap = settings[Setting.CI_CAP],
        reviewContract = settings[Setting.REVIEW_CONTRACT],
        highRiskPaths = settings[Setting.HIGH_RISK_PATHS],
        reviewChecks = settings[Setting.REVIEW_CHECKS],
        findingLabels = settings[Setting.FINDING_LABELS],
        defersNits = settings[Setting.DEFER_NITS],
        ruleAfterDefects = settings[Setting.RULE_AFTER_DEFECTS],
        ruleAfterNits = settings[Setting.RULE_AFTER_NITS],
        pullLabel = settings[Setting.PULL_LABEL],
        pullState = settings[Setting.PULL_STATE],
        pullOwner = settings[Setting.PULL_OWNER],
        ticketTemplate = settings[Setting.TICKET_TEMPLATE],
        findingsGate = settings[Setting.FINDINGS_GATE],
        notifyCommand = settings[Setting.NOTIFY_CMD],
        linearApiKey = settings[Setting.LINEAR_API_KEY],
        webhook = webhook,
    )

private fun webhookOf(settings: Settings): Webhook? {
    val both = listOf(Setting.DISPATCH_WEBHOOK_URL, Setting.DISPATCH_WEBHOOK_SECRET)
    if (both.all { settings.textOf(it).isEmpty() }) return null
    return Webhook(settings[Setting.DISPATCH_WEBHOOK_URL], settings[Setting.DISPATCH_WEBHOOK_SECRET])
}
