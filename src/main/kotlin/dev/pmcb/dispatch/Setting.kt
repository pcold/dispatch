package dev.pmcb.dispatch

import java.nio.file.Path
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val HTTPS_URL = "(?U)https://[^\\s\"\\\\]+"
private const val WINDOW = "must be a number of tokens from 100000 to 1000000"
private const val WORKFLOW = "must be the path of a workflow in the repository"
private const val TEMPLATE = "must contain @@TITLE@@ and @@DESCRIPTION@@"
private const val RISK_PATHS =
    "**/migration/** **/migrations/** **/auth/** **/authentication/** **/authorization/** **/crypto/** " +
        "**/security/** **/*.tf .github/actions/** .github/workflows/**"
private val slashCommand =
    matching("(?U)(/\\S+)?", "must be one slash command without arguments, or empty") { it.ifEmpty { null } }
private val ruleCount = wholeNumber("0|[1-9][0-9]*", "must be a number")

internal sealed class Setting<out T>(val name: String) {
    abstract fun read(text: String?): T

    class Required<out T>(name: String, private val parse: Parser<T>) : Setting<T>(name) {
        override fun read(text: String?): T = parse(name, text.orEmpty())
    }

    class Optional<out T>(
        name: String,
        private val default: T,
        private val keepsEmpty: Boolean = false,
        private val parse: Parser<T>,
    ) : Setting<T>(name) {
        override fun read(text: String?): T =
            if (text == null || (text.isEmpty() && !keepsEmpty)) default else parse(name, text)
    }

    companion object {
        val HOME = Required("HOME", anyText)
        val LINEAR_API_KEY = Optional<Secret?>("LINEAR_API_KEY", null) { _, text -> Secret(text) }
        val REPO_DIR = Required("REPO_DIR", ::absolutePath)
        val DISPATCH_HOME = Required("DISPATCH_HOME", ::absolutePath)
        val WORKTREE_ROOT = Required("WORKTREE_ROOT", ::absolutePath)
        val DISPATCH_WEBHOOK_URL =
            Required("DISPATCH_WEBHOOK_URL", matching(HTTPS_URL, "must be an https URL", "", ::Secret))
        val DISPATCH_WEBHOOK_SECRET =
            Required("DISPATCH_WEBHOOK_SECRET", matching("\\P{Cc}+", "must be one line of text", "", ::Secret))
        val AUTO_COMPACT_WINDOW =
            Optional("AUTO_COMPACT_WINDOW", 200_000L, keepsEmpty = true, wholeNumber("[1-9][0-9]{5}|1000000", WINDOW))
        val MODE = Optional("MODE", "/poteto-mode", keepsEmpty = true, slashCommand)
        val PROMPT_FILE = Required("PROMPT_FILE", ::absolutePath)
        val BUILD_LOCK = Optional<Path?>("BUILD_LOCK", null, parse = ::absolutePath)
        val NOTIFY_CMD = Optional<Path?>("NOTIFY_CMD", null, parse = ::absolutePath)
        val FINDINGS_GATE = Optional<Path?>("FINDINGS_GATE", null, parse = ::absolutePath)
        val SLOT_DIR = Optional<Path?>("SLOT_DIR", null, parse = ::absolutePath)
        val MAX_JOBS = Optional("MAX_JOBS", 1L, parse = ::positive)
        val LOOP_SLEEP = Optional("LOOP_SLEEP", 30.seconds, parse = ::positiveSeconds)
        val STALL_TIMEOUT = Optional("STALL_TIMEOUT", 30.minutes, parse = ::positiveSeconds)
        val JOB_BUDGET = Optional("JOB_BUDGET", 1.hours, parse = ::positiveSeconds)
        val PROGRESS_TIMEOUT = Optional("PROGRESS_TIMEOUT", 40.minutes, parse = ::positiveSeconds)
        val REVIEW_CAP = Optional("REVIEW_CAP", 5L, parse = ::positive)
        val CI_CAP = Optional("CI_CAP", 10L, parse = ::positive)
        val MAX_TURNS = Optional<Long?>("MAX_TURNS", null, parse = ::positive)
        val MACHINE_MAX_JOBS = Required("MACHINE_MAX_JOBS", ::positive)
        val RULE_AFTER_DEFECTS = Optional("RULE_AFTER_DEFECTS", 2L, parse = ruleCount)
        val RULE_AFTER_NITS = Optional("RULE_AFTER_NITS", 3L, parse = ruleCount)
        val MAX_RESUMES = Optional("MAX_RESUMES", 2L, parse = wholeNumber("[0-9]+", "must be a number"))
        val LINEAR_TEAM = Required("LINEAR_TEAM", matching("[A-Z][A-Z0-9]*", "must be an uppercase team key") { it })
        val DEFER_NITS = Optional("DEFER_NITS", false, parse = matching("1", "must be 1 or empty") { true })
        val LOCAL_REVIEW = Required("LOCAL_REVIEW", matching("(?s)(?!/).*", WORKFLOW) { it.ifEmpty { null } })
        val TICKET_TEMPLATE =
            Optional(
                "TICKET_TEMPLATE",
                "@@TITLE@@\n\n@@DESCRIPTION@@",
                parse = matching("(?s)(?=.*@@TITLE@@).*@@DESCRIPTION@@.*", TEMPLATE) { it },
            )
        val GH_REPO = Required("GH_REPO", anyText)
        val GATES = Required("GATES", anyText)
        val BASE_BRANCH = Optional("BASE_BRANCH", "main", parse = anyText)
        val BRANCH_PREFIX = Optional("BRANCH_PREFIX", "dispatch", parse = anyText)
        val MODEL = Optional("MODEL", "opus", parse = anyText)
        val PERMISSION_MODE = Optional("PERMISSION_MODE", "bypassPermissions", parse = anyText)
        val REVIEW_CONTRACT = Optional("REVIEW_CONTRACT", ".github/review-contract.md", parse = anyText)
        val HIGH_RISK_PATHS =
            Optional("HIGH_RISK_PATHS", RISK_PATHS.split(' '), keepsEmpty = true, partsBetween("[ \t\n]"))
        val REVIEW_CHECKS = Optional("REVIEW_CHECKS", emptyList(), parse = partsBetween("\n"))
        val FINDING_LABELS =
            Optional("FINDING_LABELS", listOf("DEFECT", "NEEDS JUSTIFICATION"), parse = partsBetween("\n"))
        val PULL_LABEL = Optional<String?>("PULL_LABEL", null, parse = anyText)
        val PULL_STATE = Optional("PULL_STATE", "Todo", parse = anyText)
        val PULL_OWNER = Optional<String?>("PULL_OWNER", null, parse = anyText)
    }
}
