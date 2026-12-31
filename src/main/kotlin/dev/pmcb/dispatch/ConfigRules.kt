package dev.pmcb.dispatch

import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isExecutable
import kotlin.io.path.isReadable
import kotlin.time.Duration.Companion.seconds

private class Rule(
    private val keys: List<Key>,
    private val demand: String,
    private val onlyWith: Key? = null,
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
            listOf(Key.AUTO_COMPACT_WINDOW),
            "must be a number of tokens from 100000 to 1000000",
            accepts = Regex("[1-9][0-9]{5}|1000000")::matches,
        ),
        Rule(
            listOf(Key.MODE),
            "must be one slash command without arguments, or empty",
            accepts = Regex("(?U)(/\\S+)?")::matches,
        ),
        Rule(
            listOf(Key.PROMPT_FILE, Key.BUILD_LOCK, Key.NOTIFY_CMD, Key.FINDINGS_GATE, Key.SLOT_DIR),
            ABSOLUTE,
            accepts = ::isAbsoluteOrEmpty,
        ),
        Rule(
            listOf(
                Key.MAX_JOBS,
                Key.LOOP_SLEEP,
                Key.STALL_TIMEOUT,
                Key.JOB_BUDGET,
                Key.PROGRESS_TIMEOUT,
                Key.REVIEW_CAP,
                Key.CI_CAP,
            ),
            POSITIVE,
            accepts = ::isPositive,
        ),
        Rule(listOf(Key.MAX_TURNS), POSITIVE, onlyWith = Key.MAX_TURNS, accepts = ::isPositive),
        Rule(listOf(Key.MACHINE_MAX_JOBS), POSITIVE, onlyWith = Key.SLOT_DIR, accepts = ::isPositive),
        Rule(listOf(Key.RULE_AFTER_DEFECTS, Key.RULE_AFTER_NITS), "must be a number") { it == "0" || isPositive(it) },
        Rule(listOf(Key.MAX_RESUMES), "must be a number") {
            Regex("[0-9]+").matches(it) && it.toLongOrNull() != null
        },
        Rule(
            listOf(Key.LINEAR_TEAM),
            "must be an uppercase team key",
            accepts = Regex("[A-Z][A-Z0-9]*")::matches,
        ),
        Rule(listOf(Key.DEFER_NITS), "must be 1 or empty") { it in setOf("", "1") },
        Rule(listOf(Key.LOCAL_REVIEW), "must be the path of a workflow in the repository") { !it.startsWith("/") },
        Rule(listOf(Key.TICKET_TEMPLATE), "must contain @@TITLE@@ and @@DESCRIPTION@@") {
            "@@TITLE@@" in it && "@@DESCRIPTION@@" in it
        },
        Rule(listOf(Key.FINDINGS_GATE), "is not executable", onlyWith = Key.FINDINGS_GATE) {
            isPathThat(it, Path::isExecutable)
        },
    )

private val webhookUrl = Regex("(?U)https://[^\\s\"\\\\]+")
private val lineOfText = Regex("\\P{Cc}+")

internal const val ABSOLUTE = "must be an absolute path"

internal fun isAbsoluteOrEmpty(path: String): Boolean = path.isEmpty() || path.startsWith("/")

internal fun isPathThat(text: String, accepts: (Path) -> Boolean): Boolean =
    Path.of(text).let { accepts(it) && (!text.endsWith("/") || it.isDirectory()) }

private fun isPositive(text: String) = Regex("[1-9][0-9]*").matches(text) && text.toLongOrNull() != null

internal fun configOf(set: Values, command: String): Config {
    listOf(Key.LINEAR_TEAM, Key.GH_REPO, Key.PROMPT_FILE, Key.GATES).find { set[it].isNullOrEmpty() }
        ?.let { refuse("config: $it is required") }
    set[Key.LOCAL_REVIEW] ?: refuse("config: LOCAL_REVIEW is required. Set it to \"\" to turn the local review off")
    val values = Key.entries.mapNotNull { key -> valueOf(key, set)?.let { key to it } }.toMap()
    rules.forEach { it.check(values) }
    val promptFile = values.getValue(Key.PROMPT_FILE)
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

private fun valueOf(key: Key, set: Values) =
    set[key]?.takeIf { it.isNotEmpty() || key.keepsEmpty } ?: key.default

private fun typed(values: Values): Config {
    val text = { key: Key -> values.getValue(key) }
    val optional = { key: Key -> values[key]?.ifEmpty { null } }
    val path = { key: Key -> optional(key)?.let(Path::of) }
    val number = { key: Key -> text(key).toLong() }
    val lines = { key: Key -> values[key].orEmpty().split('\n').filter { it.isNotEmpty() } }
    return Config(
        repository = Path.of(text(Key.REPO_DIR)),
        home = Path.of(text(Key.DISPATCH_HOME)),
        worktrees = Path.of(text(Key.WORKTREE_ROOT)),
        linearTeam = text(Key.LINEAR_TEAM),
        githubRepository = text(Key.GH_REPO),
        promptFile = Path.of(text(Key.PROMPT_FILE)),
        gates = text(Key.GATES),
        localReview = optional(Key.LOCAL_REVIEW),
        baseBranch = text(Key.BASE_BRANCH),
        branchPrefix = text(Key.BRANCH_PREFIX),
        maxJobs = number(Key.MAX_JOBS),
        slots = path(Key.SLOT_DIR)?.let { SlotLimit(it, number(Key.MACHINE_MAX_JOBS)) },
        model = text(Key.MODEL),
        mode = optional(Key.MODE),
        permissionMode = text(Key.PERMISSION_MODE),
        buildLock = path(Key.BUILD_LOCK),
        loopSleep = number(Key.LOOP_SLEEP).seconds,
        stallTimeout = number(Key.STALL_TIMEOUT).seconds,
        progressTimeout = number(Key.PROGRESS_TIMEOUT).seconds,
        jobBudget = number(Key.JOB_BUDGET).seconds,
        maxTurns = optional(Key.MAX_TURNS)?.toLong(),
        autoCompactWindow = number(Key.AUTO_COMPACT_WINDOW),
        maxResumes = number(Key.MAX_RESUMES),
        reviewCap = number(Key.REVIEW_CAP),
        ciCap = number(Key.CI_CAP),
        reviewContract = text(Key.REVIEW_CONTRACT),
        highRiskPaths = text(Key.HIGH_RISK_PATHS).split(' ', '\t', '\n').filter { it.isNotEmpty() },
        reviewChecks = lines(Key.REVIEW_CHECKS),
        findingLabels = lines(Key.FINDING_LABELS),
        defersNits = optional(Key.DEFER_NITS) != null,
        ruleAfterDefects = number(Key.RULE_AFTER_DEFECTS),
        ruleAfterNits = number(Key.RULE_AFTER_NITS),
        pullLabel = optional(Key.PULL_LABEL),
        pullState = text(Key.PULL_STATE),
        pullOwner = optional(Key.PULL_OWNER),
        ticketTemplate = text(Key.TICKET_TEMPLATE),
        findingsGate = path(Key.FINDINGS_GATE),
        notifyCommand = path(Key.NOTIFY_CMD),
        linearApiKey = optional(Key.LINEAR_API_KEY)?.let(::Secret),
        webhook = null,
    )
}

private fun webhookOf(values: Values): Webhook? {
    val url = values[Key.DISPATCH_WEBHOOK_URL].orEmpty()
    val secret = values[Key.DISPATCH_WEBHOOK_SECRET].orEmpty()
    if (url.isEmpty() && secret.isEmpty()) return null
    if (!webhookUrl.matches(url)) refuse("DISPATCH_WEBHOOK_URL must be an https URL")
    if (!lineOfText.matches(secret)) refuse("DISPATCH_WEBHOOK_SECRET must be one line of text")
    return Webhook(Secret(url), Secret(secret))
}
