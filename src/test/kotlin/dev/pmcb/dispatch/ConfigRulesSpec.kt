package dev.pmcb.dispatch

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE
import java.nio.file.attribute.PosixFilePermission.OWNER_READ
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val emptyMeansDefault =
    listOf(
        Setting.BASE_BRANCH,
        Setting.BRANCH_PREFIX,
        Setting.MAX_JOBS,
        Setting.SLOT_DIR,
        Setting.MODEL,
        Setting.PERMISSION_MODE,
        Setting.BUILD_LOCK,
        Setting.LOOP_SLEEP,
        Setting.STALL_TIMEOUT,
        Setting.PROGRESS_TIMEOUT,
        Setting.JOB_BUDGET,
        Setting.MAX_TURNS,
        Setting.MAX_RESUMES,
        Setting.REVIEW_CAP,
        Setting.CI_CAP,
        Setting.REVIEW_CONTRACT,
        Setting.REVIEW_CHECKS,
        Setting.FINDING_LABELS,
        Setting.DEFER_NITS,
        Setting.RULE_AFTER_DEFECTS,
        Setting.RULE_AFTER_NITS,
        Setting.PULL_LABEL,
        Setting.PULL_STATE,
        Setting.PULL_OWNER,
        Setting.TICKET_TEMPLATE,
        Setting.FINDINGS_GATE,
        Setting.NOTIFY_CMD,
    )

private val highRiskPaths =
    listOf(
        "**/migration/**",
        "**/migrations/**",
        "**/auth/**",
        "**/authentication/**",
        "**/authorization/**",
        "**/crypto/**",
        "**/security/**",
        "**/*.tf",
        ".github/actions/**",
        ".github/workflows/**",
    )

private fun Sandbox.defaults() =
    Config(
        repository = root.resolve("repo"),
        home = home,
        worktrees = root.resolve("wt"),
        linearTeam = "ABC",
        githubRepository = "example-owner/example-repo",
        promptFile = root.resolve("prompt.md"),
        gates = "make a && make \"b|c\" \\\\1",
        localReview = null,
        baseBranch = "main",
        branchPrefix = "dispatch",
        maxJobs = 1,
        slots = null,
        model = "opus",
        mode = "/poteto-mode",
        permissionMode = "bypassPermissions",
        buildLock = null,
        loopSleep = 30.seconds,
        stallTimeout = 30.minutes,
        progressTimeout = 40.minutes,
        jobBudget = 1.hours,
        maxTurns = null,
        autoCompactWindow = 200_000,
        maxResumes = 2,
        reviewCap = 5,
        ciCap = 10,
        reviewContract = ".github/review-contract.md",
        highRiskPaths = highRiskPaths,
        reviewChecks = emptyList(),
        findingLabels = listOf("DEFECT", "NEEDS JUSTIFICATION"),
        defersNits = false,
        ruleAfterDefects = 2,
        ruleAfterNits = 3,
        pullLabel = null,
        pullState = "Todo",
        pullOwner = null,
        ticketTemplate = "@@TITLE@@\n\n@@DESCRIPTION@@",
        findingsGate = null,
        notifyCommand = null,
        linearApiKey = null,
        webhook = null,
    )

class ConfigRulesSpec : FunSpec({
    fun refuses(message: String, vararg lines: String, command: String = "install") =
        withClue(lines.toList()) {
            sandbox {
                lines.forEach { if (it.startsWith("DISPATCH_WEBHOOK_")) machine(it) else config(it) }

                dispatch(command) shouldBe Run(1, "dispatch: $message\n")
            }
        }

    test("a key that is not set has its default") {
        sandbox { load() shouldBe defaults() }
    }

    test("a key that is set to nothing has its default") {
        sandbox {
            emptyMeansDefault.forEach { config("${it.name}=") }

            load() shouldBe defaults()
        }
    }

    test("an empty MODE or HIGH_RISK_PATHS turns it off") {
        sandbox {
            config("MODE=\"\"", "HIGH_RISK_PATHS=\"\"")

            load() shouldBe defaults().copy(mode = null, highRiskPaths = emptyList())
        }
    }

    test("each key sets its value") {
        sandbox {
            val gate =
                root.resolve("gate").apply {
                    writeText("")
                }.setPosixFilePermissions(setOf(OWNER_READ, OWNER_EXECUTE))
            environment["LINEAR_API_KEY"] = "private"
            config(
                "LINEAR_TEAM=X1",
                "GH_REPO=a/b",
                "GATES=true",
                "LOCAL_REVIEW=.github/workflows/review.yml",
                "BASE_BRANCH=trunk",
                "BRANCH_PREFIX=x_1/y.z-2",
                "MAX_JOBS=3",
                "SLOT_DIR=/slots",
                "MACHINE_MAX_JOBS=6",
                "MODEL=other-model",
                "MODE=/my-plugin:my-mode",
                "PERMISSION_MODE=plan",
                "BUILD_LOCK=/lock",
                "LOOP_SLEEP=1",
                "STALL_TIMEOUT=2",
                "PROGRESS_TIMEOUT=3",
                "JOB_BUDGET=4",
                "MAX_TURNS=300",
                "AUTO_COMPACT_WINDOW=100000",
                "MAX_RESUMES=0",
                "REVIEW_CAP=6",
                "CI_CAP=7",
                "REVIEW_CONTRACT=rules.md",
                "HIGH_RISK_PATHS=\"a/** b/**\\nc/**\"",
                "REVIEW_CHECKS=\"review / a\\nreview / b\"",
                "FINDING_LABELS=\"DEFECT\\n\\nNIT\\n\"",
                "DEFER_NITS=1",
                "RULE_AFTER_DEFECTS=0",
                "RULE_AFTER_NITS=10",
                "PULL_LABEL=\"dispatch ready\"",
                "PULL_STATE=Ready",
                "PULL_OWNER=agent",
                "TICKET_TEMPLATE=\"@@DESCRIPTION@@ @@TITLE@@\"",
                "FINDINGS_GATE='$gate'",
                "NOTIFY_CMD=/notify",
            )

            load() shouldBe
                defaults().copy(
                    linearTeam = "X1",
                    githubRepository = "a/b",
                    gates = "true",
                    localReview = ".github/workflows/review.yml",
                    baseBranch = "trunk",
                    branchPrefix = "x_1/y.z-2",
                    maxJobs = 3,
                    slots = SlotLimit(Path.of("/slots"), 6),
                    model = "other-model",
                    mode = "/my-plugin:my-mode",
                    permissionMode = "plan",
                    buildLock = Path.of("/lock"),
                    loopSleep = 1.seconds,
                    stallTimeout = 2.seconds,
                    progressTimeout = 3.seconds,
                    jobBudget = 4.seconds,
                    maxTurns = 300,
                    autoCompactWindow = 100_000,
                    maxResumes = 0,
                    reviewCap = 6,
                    ciCap = 7,
                    reviewContract = "rules.md",
                    highRiskPaths = listOf("a/**", "b/**", "c/**"),
                    reviewChecks = listOf("review / a", "review / b"),
                    findingLabels = listOf("DEFECT", "NIT"),
                    defersNits = true,
                    ruleAfterDefects = 0,
                    ruleAfterNits = 10,
                    pullLabel = "dispatch ready",
                    pullState = "Ready",
                    pullOwner = "agent",
                    ticketTemplate = "@@DESCRIPTION@@ @@TITLE@@",
                    findingsGate = gate,
                    notifyCommand = Path.of("/notify"),
                    linearApiKey = Secret("private"),
                )
        }
    }

    listOf(
        "MAX_JOBS",
        "LOOP_SLEEP",
        "STALL_TIMEOUT",
        "JOB_BUDGET",
        "PROGRESS_TIMEOUT",
        "REVIEW_CAP",
        "CI_CAP",
        "MAX_TURNS",
        "MACHINE_MAX_JOBS",
    ).forEach { key ->
        test("$key must be a positive integer") {
            val limit = arrayOf("SLOT_DIR=/slots", "MACHINE_MAX_JOBS=1")
            listOf("0", "01", "1h", "-1", "+1", "1.5", "' 1'", "\"1\\n\"", "9223372036854775808").forEach { value ->
                refuses("config: $key must be a positive integer", *limit, "$key=$value")
            }
        }
    }

    test("SLOT_DIR needs MACHINE_MAX_JOBS from the config") {
        val message = "config: MACHINE_MAX_JOBS must be a positive integer"
        refuses(message, "SLOT_DIR=/slots", "MACHINE_MAX_JOBS=")
        sandbox {
            environment["MACHINE_MAX_JOBS"] = "3"
            config("SLOT_DIR=/slots")

            dispatch("install") shouldBe Run(1, "dispatch: $message\n")
        }
    }

    test("MACHINE_MAX_JOBS has no effect without SLOT_DIR") {
        sandbox {
            config("MACHINE_MAX_JOBS=many")

            load() shouldBe defaults()
        }
    }

    listOf("RULE_AFTER_DEFECTS", "RULE_AFTER_NITS").forEach { key ->
        test("$key must be a number without a leading zero") {
            listOf("many", "02", "-1", "9223372036854775808").forEach {
                refuses("config: $key must be a number", "$key=$it")
            }
        }
    }

    test("MAX_RESUMES must be a number and can have a leading zero") {
        listOf("many", "-1", "1.5", "9223372036854775808").forEach {
            refuses("config: MAX_RESUMES must be a number", "MAX_RESUMES=$it")
        }
        sandbox {
            config("MAX_RESUMES=010")

            load().maxResumes shouldBe 10
        }
    }

    test("AUTO_COMPACT_WINDOW must be from 100000 to 1000000 and not empty") {
        listOf("", "99999", "1000001", "0100000", "200k").forEach {
            refuses(
                "config: AUTO_COMPACT_WINDOW must be a number of tokens from 100000 to 1000000",
                "AUTO_COMPACT_WINDOW=$it",
            )
        }
        sandbox {
            config("AUTO_COMPACT_WINDOW=1000000")

            load().autoCompactWindow shouldBe 1_000_000
        }
    }

    test("MODE must be one slash command") {
        listOf("my-mode", "'/my-mode now'", "\"/my-mode\\nmore\"", "\"/my-mode\\n\"", "/").forEach {
            refuses("config: MODE must be one slash command without arguments, or empty", "MODE=$it")
        }
    }

    test("a Unicode space is a space in MODE and in the webhook URL") {
        refuses("config: MODE must be one slash command without arguments, or empty", "MODE='/a\u3000b'")
        refuses(
            "DISPATCH_WEBHOOK_URL must be an https URL",
            "DISPATCH_WEBHOOK_SECRET=x",
            "DISPATCH_WEBHOOK_URL='https://a/\u3000x'",
            command = "once",
        )
    }

    test("LINEAR_TEAM must be an uppercase key") {
        listOf("abc", "Abc", "1A", "A-B", "' ABC'").forEach {
            refuses("config: LINEAR_TEAM must be an uppercase team key", "LINEAR_TEAM=$it")
        }
    }

    test("DEFER_NITS must be 1 or empty") {
        listOf("yes", "0", "11").forEach { refuses("config: DEFER_NITS must be 1 or empty", "DEFER_NITS=$it") }
    }

    test("LOCAL_REVIEW must not be an absolute path") {
        refuses("config: LOCAL_REVIEW must be the path of a workflow in the repository", "LOCAL_REVIEW=/review.yml")
    }

    test("TICKET_TEMPLATE must have the title and the description") {
        listOf("text", "@@TITLE@@", "@@DESCRIPTION@@").forEach {
            refuses("config: TICKET_TEMPLATE must contain @@TITLE@@ and @@DESCRIPTION@@", "TICKET_TEMPLATE='$it'")
        }
    }

    test("a refused MACHINE_MAX_JOBS is reported before the rules that follow it") {
        val message = "config: MACHINE_MAX_JOBS must be a positive integer"
        refuses(message, "SLOT_DIR=/slots", "RULE_AFTER_NITS=many", "LINEAR_TEAM=abc")
    }

    test("refused settings are reported in the order of dispatch.sh") {
        val positive = "must be a positive integer"
        val path = "must be an absolute path"
        sandbox {
            val gate = root.resolve("file").apply { writeText("") }
            val steps =
                listOf(
                    Triple("AUTO_COMPACT_WINDOW", "must be a number of tokens from 100000 to 1000000", "200000"),
                    Triple("MODE", "must be one slash command without arguments, or empty", ""),
                    Triple("PROMPT_FILE", path, "'$root/prompt.md'"),
                    Triple("BUILD_LOCK", path, ""),
                    Triple("NOTIFY_CMD", path, ""),
                    Triple("FINDINGS_GATE", path, "'$gate'"),
                    Triple("SLOT_DIR", path, "/slots"),
                    Triple("MAX_JOBS", positive, "1"),
                    Triple("LOOP_SLEEP", positive, "1"),
                    Triple("STALL_TIMEOUT", positive, "1"),
                    Triple("JOB_BUDGET", positive, "1"),
                    Triple("PROGRESS_TIMEOUT", positive, "1"),
                    Triple("REVIEW_CAP", positive, "1"),
                    Triple("CI_CAP", positive, "1"),
                    Triple("MAX_TURNS", positive, "1"),
                    Triple("MACHINE_MAX_JOBS", positive, "1"),
                    Triple("RULE_AFTER_DEFECTS", "must be a number", "1"),
                    Triple("RULE_AFTER_NITS", "must be a number", "1"),
                    Triple("MAX_RESUMES", "must be a number", "1"),
                    Triple("LINEAR_TEAM", "must be an uppercase team key", "ABC"),
                    Triple("DEFER_NITS", "must be 1 or empty", ""),
                    Triple("LOCAL_REVIEW", "must be the path of a workflow in the repository", ""),
                    Triple("TICKET_TEMPLATE", "must contain @@TITLE@@ and @@DESCRIPTION@@", ""),
                )
            steps.forEach { (key) -> config(if (key == "LOCAL_REVIEW") "$key=/wrong" else "$key=wrong") }

            steps.forEach { (key, demand, right) ->
                dispatch("install") shouldBe Run(1, "dispatch: config: $key $demand\n")
                config("$key=$right")
            }
            dispatch("install") shouldBe Run(1, "dispatch: config: FINDINGS_GATE is not executable\n")
        }
    }

    test("PROMPT_FILE with a slash after a file is refused as it was written") {
        sandbox {
            val prompt = "$root//prompt.md"
            config("PROMPT_FILE='$prompt'")
            load("status").promptFile shouldBe root.resolve("prompt.md")

            config("PROMPT_FILE='$prompt/'")
            dispatch("status") shouldBe Run(1, "dispatch: config: cannot read PROMPT_FILE $prompt/\n")
        }
    }

    test("FINDINGS_GATE must be an executable that exists") {
        sandbox {
            root.resolve("file").writeText("")
            root.resolve("gate").apply { writeText("") }.setPosixFilePermissions(setOf(OWNER_READ, OWNER_EXECUTE))
            listOf("file", "missing", "gate/").forEach { name ->
                config("FINDINGS_GATE='$root/$name'")

                dispatch("install") shouldBe Run(1, "dispatch: config: FINDINGS_GATE is not executable\n")
            }
        }
    }

    listOf("run", "once").forEach { command ->
        test("$command refuses a webhook without both valid values and does not print them") {
            val url = "DISPATCH_WEBHOOK_URL must be an https URL"
            val secret = "DISPATCH_WEBHOOK_SECRET must be one line of text"
            refuses(secret, "DISPATCH_WEBHOOK_URL=https://hidden-value.example", command = command)
            refuses(url, "DISPATCH_WEBHOOK_SECRET=hidden-value", command = command)
            listOf("http://a", "https://", "'https://a/ x'", "'https://a/\"x'", "'https://a/\\x'", "\"https://a\\n\"")
                .forEach {
                    refuses(url, "DISPATCH_WEBHOOK_SECRET=x", "DISPATCH_WEBHOOK_URL=$it", command = command)
                }
            listOf("\"hidden-value\\nx\"", "'a\tb'", "'a\u007Fb'").forEach {
                refuses(secret, "DISPATCH_WEBHOOK_URL=https://a", "DISPATCH_WEBHOOK_SECRET=$it", command = command)
            }
        }

        test("$command needs LINEAR_API_KEY for PULL_LABEL") {
            refuses("PULL_LABEL needs LINEAR_API_KEY in the environment", "PULL_LABEL=ready", command = command)
            sandbox {
                config("PULL_LABEL=ready")
                environment["LINEAR_API_KEY"] = "hidden-value"

                load(command).pullLabel shouldBe "ready"
            }
        }
    }

    test("a command that starts no session works without the secrets") {
        sandbox {
            machine("DISPATCH_WEBHOOK_URL=https://hidden-value.example")
            config("PULL_LABEL=ready")

            listOf("install", "status", "cleanup", "hold", "release").forEach { load(it).webhook shouldBe null }
        }
    }

    test("the webhook of the machine file has priority over the environment") {
        sandbox {
            environment += mapOf("DISPATCH_WEBHOOK_URL" to "https://a", "DISPATCH_WEBHOOK_SECRET" to "a b")
            load("once").webhook shouldBe Webhook(Secret("https://a"), Secret("a b"))

            machine("DISPATCH_WEBHOOK_URL=https://b")
            load("once").webhook shouldBe Webhook(Secret("https://b"), Secret("a b"))

            machine("DISPATCH_WEBHOOK_URL=", "DISPATCH_WEBHOOK_SECRET=")
            load("once").webhook shouldBe null
        }
    }

    test("an empty LINEAR_API_KEY counts as unset") {
        sandbox {
            environment["LINEAR_API_KEY"] = ""

            load() shouldBe defaults()
        }
    }

    test("a config that is printed does not show its secrets") {
        sandbox {
            environment["LINEAR_API_KEY"] = "hidden-value"
            machine("DISPATCH_WEBHOOK_URL=https://hidden-value.example", "DISPATCH_WEBHOOK_SECRET=hidden-value")

            "${load("once")}" shouldNotContain "hidden-value"
        }
    }
})
