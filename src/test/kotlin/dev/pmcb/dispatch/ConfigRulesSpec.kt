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

private fun Sandbox.defaults(): Map<Setting<*>, Any?> =
    mapOf(
        Setting.REPO_DIR to root.resolve("repo"),
        Setting.DISPATCH_HOME to home,
        Setting.WORKTREE_ROOT to root.resolve("wt"),
        Setting.LINEAR_TEAM to "ABC",
        Setting.GH_REPO to "example-owner/example-repo",
        Setting.PROMPT_FILE to root.resolve("prompt.md"),
        Setting.GATES to "make a && make \"b|c\" \\\\1",
        Setting.LOCAL_REVIEW to null,
        Setting.BASE_BRANCH to "main",
        Setting.BRANCH_PREFIX to "dispatch",
        Setting.MAX_JOBS to 1L,
        Setting.SLOT_DIR to null,
        Setting.MODEL to "opus",
        Setting.MODE to "/poteto-mode",
        Setting.PERMISSION_MODE to "bypassPermissions",
        Setting.BUILD_LOCK to null,
        Setting.LOOP_SLEEP to 30.seconds,
        Setting.STALL_TIMEOUT to 30.minutes,
        Setting.PROGRESS_TIMEOUT to 40.minutes,
        Setting.JOB_BUDGET to 1.hours,
        Setting.MAX_TURNS to null,
        Setting.AUTO_COMPACT_WINDOW to 200_000L,
        Setting.MAX_RESUMES to 2L,
        Setting.REVIEW_CAP to 5L,
        Setting.CI_CAP to 10L,
        Setting.REVIEW_CONTRACT to ".github/review-contract.md",
        Setting.HIGH_RISK_PATHS to highRiskPaths,
        Setting.REVIEW_CHECKS to emptyList<String>(),
        Setting.FINDING_LABELS to listOf("DEFECT", "NEEDS JUSTIFICATION"),
        Setting.DEFER_NITS to false,
        Setting.RULE_AFTER_DEFECTS to 2L,
        Setting.RULE_AFTER_NITS to 3L,
        Setting.PULL_LABEL to null,
        Setting.PULL_STATE to "Todo",
        Setting.PULL_OWNER to null,
        Setting.TICKET_TEMPLATE to "@@TITLE@@\n\n@@DESCRIPTION@@",
        Setting.FINDINGS_GATE to null,
        Setting.NOTIFY_CMD to null,
        Setting.LINEAR_API_KEY to null,
        Setting.DISPATCH_WEBHOOK_URL to null,
        Setting.DISPATCH_WEBHOOK_SECRET to null,
    )

private fun Sandbox.loads(vararg changes: Pair<Setting<*>, Any?>) {
    val settings = load()
    (defaults() + changes).forEach { (setting, value) ->
        withClue(setting.name) { settings[setting] shouldBe value }
    }
}

class ConfigRulesSpec : FunSpec({
    fun refuses(message: String, vararg lines: String, command: String = "install") =
        withClue(lines.toList()) {
            sandbox {
                lines.forEach { if (it.startsWith("DISPATCH_WEBHOOK_")) machine(it) else config(it) }

                dispatch(command) shouldBe Run(1, "dispatch: $message\n")
            }
        }

    test("a key that is not set has its default") {
        sandbox {
            val all = environmentSettings + machineSettings + projectSettings
            defaults().keys shouldBe all.toSet() - Setting.HOME - Setting.MACHINE_MAX_JOBS

            loads()
        }
    }

    test("a key that is set to nothing has its default") {
        sandbox {
            emptyMeansDefault.forEach { config("${it.name}=") }

            loads()
        }
    }

    test("an empty MODE or HIGH_RISK_PATHS turns it off") {
        sandbox {
            config("MODE=\"\"", "HIGH_RISK_PATHS=\"\"")

            loads(Setting.MODE to null, Setting.HIGH_RISK_PATHS to emptyList<String>())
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

            loads(
                Setting.LINEAR_TEAM to "X1",
                Setting.GH_REPO to "a/b",
                Setting.GATES to "true",
                Setting.LOCAL_REVIEW to ".github/workflows/review.yml",
                Setting.BASE_BRANCH to "trunk",
                Setting.BRANCH_PREFIX to "x_1/y.z-2",
                Setting.MAX_JOBS to 3L,
                Setting.SLOT_DIR to Path.of("/slots"),
                Setting.MACHINE_MAX_JOBS to 6L,
                Setting.MODEL to "other-model",
                Setting.MODE to "/my-plugin:my-mode",
                Setting.PERMISSION_MODE to "plan",
                Setting.BUILD_LOCK to Path.of("/lock"),
                Setting.LOOP_SLEEP to 1.seconds,
                Setting.STALL_TIMEOUT to 2.seconds,
                Setting.PROGRESS_TIMEOUT to 3.seconds,
                Setting.JOB_BUDGET to 4.seconds,
                Setting.MAX_TURNS to 300L,
                Setting.AUTO_COMPACT_WINDOW to 100_000L,
                Setting.MAX_RESUMES to 0L,
                Setting.REVIEW_CAP to 6L,
                Setting.CI_CAP to 7L,
                Setting.REVIEW_CONTRACT to "rules.md",
                Setting.HIGH_RISK_PATHS to listOf("a/**", "b/**", "c/**"),
                Setting.REVIEW_CHECKS to listOf("review / a", "review / b"),
                Setting.FINDING_LABELS to listOf("DEFECT", "NIT"),
                Setting.DEFER_NITS to true,
                Setting.RULE_AFTER_DEFECTS to 0L,
                Setting.RULE_AFTER_NITS to 10L,
                Setting.PULL_LABEL to "dispatch ready",
                Setting.PULL_STATE to "Ready",
                Setting.PULL_OWNER to "agent",
                Setting.TICKET_TEMPLATE to "@@DESCRIPTION@@ @@TITLE@@",
                Setting.FINDINGS_GATE to gate,
                Setting.NOTIFY_CMD to Path.of("/notify"),
                Setting.LINEAR_API_KEY to Secret("private"),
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

            loads()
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

            load()[Setting.MAX_RESUMES] shouldBe 10L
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

            load()[Setting.AUTO_COMPACT_WINDOW] shouldBe 1_000_000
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
            load("status")[Setting.PROMPT_FILE] shouldBe root.resolve("prompt.md")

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

                load(command)[Setting.PULL_LABEL] shouldBe "ready"
            }
        }
    }

    test("a command that starts no session works without the secrets") {
        sandbox {
            machine("DISPATCH_WEBHOOK_URL=https://hidden-value.example")
            config("PULL_LABEL=ready")

            listOf("install", "status", "cleanup", "hold", "release").forEach { load(it) }
        }
    }

    test("the webhook of the machine file has priority over the environment") {
        sandbox {
            fun webhook() = load("once").let { it[Setting.DISPATCH_WEBHOOK_URL] to it[Setting.DISPATCH_WEBHOOK_SECRET] }
            environment += mapOf("DISPATCH_WEBHOOK_URL" to "https://a", "DISPATCH_WEBHOOK_SECRET" to "a b")
            webhook() shouldBe (Secret("https://a") to Secret("a b"))

            machine("DISPATCH_WEBHOOK_URL=https://b")
            webhook() shouldBe (Secret("https://b") to Secret("a b"))

            machine("DISPATCH_WEBHOOK_URL=", "DISPATCH_WEBHOOK_SECRET=")
            webhook() shouldBe (null to null)
        }
    }

    test("an empty LINEAR_API_KEY counts as unset") {
        sandbox {
            environment["LINEAR_API_KEY"] = ""

            loads()
        }
    }

    test("a config that is printed does not show its secrets") {
        sandbox {
            environment["LINEAR_API_KEY"] = "hidden-value"
            machine("DISPATCH_WEBHOOK_URL=https://hidden-value.example", "DISPATCH_WEBHOOK_SECRET=hidden-value")

            val settings = load("once")
            "$settings ${environmentSettings.map { settings[it] }}" shouldNotContain "hidden-value"
        }
    }
})
