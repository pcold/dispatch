package dev.pmcb.dispatch

import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isExecutable
import kotlin.io.path.isReadable
import kotlin.time.Duration.Companion.seconds

private val defaultsIfUnset =
    mapOf(
        "MODE" to "/poteto-mode",
        "AUTO_COMPACT_WINDOW" to "200000",
        "HIGH_RISK_PATHS" to
            "**/migration/** **/migrations/** **/auth/** **/authentication/** **/authorization/** **/crypto/** " +
            "**/security/** **/*.tf .github/actions/** .github/workflows/**",
    )
private val defaultsIfEmpty =
    mapOf(
        "BASE_BRANCH" to "main",
        "BRANCH_PREFIX" to "dispatch",
        "MAX_JOBS" to "1",
        "MODEL" to "opus",
        "PERMISSION_MODE" to "bypassPermissions",
        "LOOP_SLEEP" to "30",
        "STALL_TIMEOUT" to "1800",
        "PROGRESS_TIMEOUT" to "2400",
        "JOB_BUDGET" to "3600",
        "MAX_RESUMES" to "2",
        "FINDING_LABELS" to "DEFECT\nNEEDS JUSTIFICATION",
        "REVIEW_CAP" to "5",
        "CI_CAP" to "10",
        "REVIEW_CONTRACT" to ".github/review-contract.md",
        "RULE_AFTER_DEFECTS" to "2",
        "RULE_AFTER_NITS" to "3",
        "PULL_STATE" to "Todo",
        "TICKET_TEMPLATE" to "@@TITLE@@\n\n@@DESCRIPTION@@",
    )

private class Rule(
    private vararg val keys: String,
    private val demand: String,
    private val onlyWith: String? = null,
    private val accepts: (String) -> Boolean,
) {
    fun check(values: Values) {
        if (onlyWith != null && values[onlyWith].isNullOrEmpty()) return
        keys.find { !accepts(values[it].orEmpty()) }?.let { refuse("config: $it $demand") }
    }
}

private const val POSITIVE = "must be a positive integer"

private val rules =
    listOf(
        Rule(
            "AUTO_COMPACT_WINDOW",
            demand = "must be a number of tokens from 100000 to 1000000",
            accepts = Regex("[1-9][0-9]{5}|1000000")::matches,
        ),
        Rule(
            "MODE",
            demand = "must be one slash command without arguments, or empty",
            accepts = Regex("(/\\S+)?")::matches,
        ),
        Rule("PROMPT_FILE", "BUILD_LOCK", "NOTIFY_CMD", "FINDINGS_GATE", "SLOT_DIR", demand = ABSOLUTE) {
            isAbsoluteOrEmpty(it)
        },
        Rule(
            "MAX_JOBS",
            "LOOP_SLEEP",
            "STALL_TIMEOUT",
            "JOB_BUDGET",
            "PROGRESS_TIMEOUT",
            "REVIEW_CAP",
            "CI_CAP",
            demand = POSITIVE,
            accepts = ::isPositive,
        ),
        Rule("MAX_TURNS", demand = POSITIVE) { it.isEmpty() || isPositive(it) },
        Rule("MACHINE_MAX_JOBS", demand = POSITIVE, onlyWith = "SLOT_DIR", accepts = ::isPositive),
        Rule("RULE_AFTER_DEFECTS", "RULE_AFTER_NITS", demand = "must be a number") { it == "0" || isPositive(it) },
        Rule("MAX_RESUMES", demand = "must be a number") { Regex("[0-9]+").matches(it) && it.toLongOrNull() != null },
        Rule("LINEAR_TEAM", demand = "must be an uppercase team key", accepts = Regex("[A-Z][A-Z0-9]*")::matches),
        Rule("DEFER_NITS", demand = "must be 1 or empty") { it in setOf("", "1") },
        Rule("LOCAL_REVIEW", demand = "must be the path of a workflow in the repository") { !it.startsWith("/") },
        Rule("TICKET_TEMPLATE", demand = "must contain @@TITLE@@ and @@DESCRIPTION@@") {
            "@@TITLE@@" in it && "@@DESCRIPTION@@" in it
        },
        Rule("FINDINGS_GATE", demand = "is not executable") { it.isEmpty() || isPathThat(it, Path::isExecutable) },
    )

private val webhookUrl = Regex("https://[^\\s\"\\\\]+")
private val lineOfText = Regex("\\P{Cc}+")

internal const val ABSOLUTE = "must be an absolute path"

internal fun isAbsoluteOrEmpty(path: String): Boolean = path.isEmpty() || path.startsWith("/")

internal fun isPathThat(text: String, accepts: (Path) -> Boolean): Boolean =
    Path.of(text).let { accepts(it) && (!text.endsWith("/") || it.isDirectory()) }

private fun isPositive(text: String) = Regex("[1-9][0-9]*").matches(text) && text.toLongOrNull() != null

internal fun configOf(set: Values, command: String): Config {
    listOf("LINEAR_TEAM", "GH_REPO", "PROMPT_FILE", "GATES").find { set[it].isNullOrEmpty() }
        ?.let { refuse("config: $it is required") }
    if ("LOCAL_REVIEW" !in set) refuse("config: LOCAL_REVIEW is required. Set it to \"\" to turn the local review off")
    val values = defaultsIfUnset + set + defaultsIfEmpty.filterKeys { set[it].isNullOrEmpty() }
    rules.forEach { it.check(values) }
    val promptFile = values.getValue("PROMPT_FILE")
    if (command != "install" && !isPathThat(promptFile, Path::isReadable)) {
        refuse("config: cannot read PROMPT_FILE $promptFile")
    }
    val config = typed(values)
    if (command !in setOf("run", "once")) return config
    val webhook = webhookOf(values)
    if (config.pullLabel != null && config.linearApiKey == null) {
        refuse("PULL_LABEL needs LINEAR_API_KEY in the environment")
    }
    return config.copy(webhook = webhook)
}

private fun typed(values: Values): Config {
    val text = { key: String -> values.getValue(key) }
    val optional = { key: String -> values[key]?.ifEmpty { null } }
    val path = { key: String -> optional(key)?.let(Path::of) }
    val number = { key: String -> text(key).toLong() }
    val lines = { key: String -> values[key].orEmpty().split('\n').filter { it.isNotEmpty() } }
    return Config(
        repository = Path.of(text("REPO_DIR")),
        home = Path.of(text("DISPATCH_HOME")),
        worktrees = Path.of(text("WORKTREE_ROOT")),
        linearTeam = text("LINEAR_TEAM"),
        githubRepository = text("GH_REPO"),
        promptFile = Path.of(text("PROMPT_FILE")),
        gates = text("GATES"),
        localReview = optional("LOCAL_REVIEW"),
        baseBranch = text("BASE_BRANCH"),
        branchPrefix = text("BRANCH_PREFIX"),
        maxJobs = number("MAX_JOBS"),
        slots = path("SLOT_DIR")?.let { SlotLimit(it, number("MACHINE_MAX_JOBS")) },
        model = text("MODEL"),
        mode = optional("MODE"),
        permissionMode = text("PERMISSION_MODE"),
        buildLock = path("BUILD_LOCK"),
        loopSleep = number("LOOP_SLEEP").seconds,
        stallTimeout = number("STALL_TIMEOUT").seconds,
        progressTimeout = number("PROGRESS_TIMEOUT").seconds,
        jobBudget = number("JOB_BUDGET").seconds,
        maxTurns = optional("MAX_TURNS")?.toLong(),
        autoCompactWindow = number("AUTO_COMPACT_WINDOW"),
        maxResumes = number("MAX_RESUMES"),
        reviewCap = number("REVIEW_CAP"),
        ciCap = number("CI_CAP"),
        reviewContract = text("REVIEW_CONTRACT"),
        highRiskPaths = text("HIGH_RISK_PATHS").split(' ', '\t', '\n').filter { it.isNotEmpty() },
        reviewChecks = lines("REVIEW_CHECKS"),
        findingLabels = lines("FINDING_LABELS"),
        defersNits = optional("DEFER_NITS") != null,
        ruleAfterDefects = number("RULE_AFTER_DEFECTS"),
        ruleAfterNits = number("RULE_AFTER_NITS"),
        pullLabel = optional("PULL_LABEL"),
        pullState = text("PULL_STATE"),
        pullOwner = optional("PULL_OWNER"),
        ticketTemplate = text("TICKET_TEMPLATE"),
        findingsGate = path("FINDINGS_GATE"),
        notifyCommand = path("NOTIFY_CMD"),
        linearApiKey = optional("LINEAR_API_KEY")?.let(::Secret),
        webhook = null,
    )
}

private fun webhookOf(values: Values): Webhook? {
    val url = values["DISPATCH_WEBHOOK_URL"].orEmpty()
    val secret = values["DISPATCH_WEBHOOK_SECRET"].orEmpty()
    if (url.isEmpty() && secret.isEmpty()) return null
    if (!webhookUrl.matches(url)) refuse("DISPATCH_WEBHOOK_URL must be an https URL")
    if (!lineOfText.matches(secret)) refuse("DISPATCH_WEBHOOK_SECRET must be one line of text")
    return Webhook(Secret(url), Secret(secret))
}
