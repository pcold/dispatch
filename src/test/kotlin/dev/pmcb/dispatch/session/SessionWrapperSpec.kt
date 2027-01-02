package dev.pmcb.dispatch.session

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.git.BRANCH
import dev.pmcb.dispatch.git.GitSandbox
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.process.isBillingVariable
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.maps.shouldContainAll
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.deleteIfExists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.seconds

private val billing =
    listOf(
        "ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_BASE_URL", "CLAUDE_CODE_USE_BEDROCK",
        "CLAUDE_CODE_USE_VERTEX", "CLAUDE_CODE_USE_FOUNDRY",
    )
private const val INACTIVE = "the push guard is not active"

private fun SessionSandbox.refusedBecause(reason: String) {
    exitFile.readText() shouldBe "98\n"
    errors() shouldContain "dispatch: session not started, because "
    errors() shouldContain reason
    started.shouldBeEmpty()
}

private fun SessionSandbox.pushesToMain(folder: Path): Outcome {
    inSession("git", "-C", "$folder", "commit", "-q", "--allow-empty", "-m", "new") shouldBe Outcome(0)
    return inSession("git", "-C", "$folder", "push", "-q", "origin", "HEAD:main")
}

private fun Outcome.isRefused() {
    succeeded shouldBe false
    errors shouldContain "dispatch: refused to push to main"
}

private fun SessionSandbox.hostSetting(key: String, value: String) {
    variables += mapOf("GIT_CONFIG_COUNT" to "1", "GIT_CONFIG_KEY_0" to key, "GIT_CONFIG_VALUE_0" to value)
}

private fun GitSandbox.useClone(name: String) {
    val clone = root.resolve(name)
    repository.folder.moveTo(clone)
    set(Setting.REPO_DIR, "$clone")
}

class SessionWrapperSpec : FunSpec({
    test("claude gets the session first and then the model and the permissions and the settings") {
        sessionSandbox {
            val settings =
                """{"autoCompactEnabled":true,"env":{"CLAUDE_CODE_AUTO_COMPACT_WINDOW":"300000",""" +
                    """"CLAUDE_AUTOCOMPACT_PCT_OVERRIDE":"","DISABLE_AUTO_COMPACT":""}}"""
            val common =
                listOf("--settings", settings, "--output-format", "stream-json", "--verbose")
            val first = job().copy(model = "m", permissionMode = "plan", autoCompactWindow = 300_000)

            run(first) shouldBe 0
            run(first.copy(isResumed = true, maxTurns = 7)) shouldBe 0

            val rest = listOf("--model", "m", "--permission-mode", "plan") + common
            started.map { it.words } shouldBe
                listOf(
                    listOf("claude", "-p", "--session-id", first.session) + rest,
                    listOf("claude", "-p", "--resume", first.session) + rest + listOf("--max-turns", "7"),
                )
        }
    }

    test("the session runs in its worktree and its output and errors are in the log") {
        sessionSandbox {
            claude = "pwd; echo problem >&2"

            run() shouldBe 0

            output() shouldBe "${git.folder}\n"
            errors() shouldBe "problem\n"
        }
    }

    listOf("/poteto-mode", "/my-mode").forEach { mode ->
        test("the mode $mode is the first line of a new and of a resumed session") {
            sessionSandbox {
                listOf(false, true).forEach { isResumed ->
                    prompt.writeText("Do ABC-1 é\n\nText")
                    run(job().copy(mode = mode, isResumed = isResumed)) shouldBe 0
                    output() shouldBe "$mode\nDo ABC-1 é\n\nText"
                    prompt.readText() shouldBe output()
                }
            }
        }
    }

    test("without a mode the prompt stays as it is") {
        sessionSandbox {
            listOf("Do ABC-1\n", "").forEach { text ->
                prompt.writeText(text)
                run(job().copy(mode = null)) shouldBe 0
                output() shouldBe text
                prompt.readText() shouldBe text
            }
        }
    }

    test("a session does not start without its prompt") {
        listOf("/poteto-mode", null).forEach { mode ->
            sessionSandbox {
                prompt.deleteExisting()
                run(job().copy(mode = mode)) shouldBe 98
                refusedBecause(prompt.name)
            }
        }
    }

    test("no billing variable reaches claude") {
        sessionSandbox {
            val others =
                listOf("ANTHROPIC_PROFILE", "CLAUDE_CODE_USE_ANTHROPIC_AWS", "CLAUDE_CODE_API_KEY_HELPER_TTL_MS")
            val kept = mapOf("CLAUDE_CODE_OAUTH_TOKEN" to "x", "MY_ANTHROPIC_API_KEY" to "x", "CLAUDE_CODE_USER" to "x")
            (billing + others).forEach { variables[it] = "x" }
            variables["ANTHROPIC_API_KEY"] = ""
            variables += kept

            run() shouldBe 0

            variablesOfClaude().keys.filter { it in billing + others }.shouldBeEmpty()
            variablesOfClaude() shouldContainAll kept
        }
    }

    test("the program knows every billing variable that dispatch.sh removes") {
        val names = Regex("[A-Z_]{5,}").findAll(Path.of("subscription-only.sh").readText()).map { it.value }.toList()

        names shouldContainAll billing
        names.filterNot(::isBillingVariable).shouldBeEmpty()
    }

    test("background work has no time limit and build-lock.sh can find the job") {
        sessionSandbox {
            run() shouldBe 0

            variablesOfClaude() shouldContainAll
                mapOf(
                    "CLAUDE_CODE_PRINT_BG_WAIT_CEILING_MS" to "0",
                    "DISPATCH_JOB_PID" to "${ProcessHandle.current().pid()}",
                )
        }
    }

    test("a command can take longer only with a local review") {
        sessionSandbox {
            listOf(null to null, "" to null, "review.yml" to "1800000").forEach { (workflow, limit) ->
                workflow?.let { variables["DISPATCH_LOCAL_REVIEW"] = it }
                run() shouldBe 0
                variablesOfClaude()["BASH_MAX_TIMEOUT_MS"] shouldBe limit
            }
        }
    }

    test("the exit code of claude replaces the exit file by a rename") {
        sessionSandbox {
            exitFile.writeText("old\n")
            val old = Files.createLink(git.root.resolve("old"), exitFile)
            listOf("exit 0" to 0, "exit 3" to 3, "kill -9 $$" to 137).forEach { (script, code) ->
                claude = script
                run() shouldBe code
                exitFile.readText() shouldBe "$code\n"
            }
            old.readText() shouldBe "old\n"
            exitFile.parent.listDirectoryEntries("ABC-1.exit*") shouldBe listOf(exitFile)
        }
    }

    test("a session without its worktree exits 97") {
        sessionSandbox {
            val file = git.root.resolve("file").apply { writeText("") }
            listOf("${git.root}/missing", "$file").forEach { worktree ->
                exitFile.writeText("")
                run(job().copy(worktree = worktree)) shouldBe 97
                exitFile.readText() shouldBe "97\n"
                started.shouldBeEmpty()
            }
        }
    }

    test("a session does not start in a folder without a repository") {
        sessionSandbox {
            listOf("${git.root.resolve("empty").createDirectory()}", "").forEach { worktree ->
                run(job().copy(worktree = worktree)) shouldBe 98
                refusedBecause(INACTIVE)
            }
        }
    }

    test("a job of another version of the engine does not start a session") {
        sessionSandbox {
            val current = job().encoded()
            val older = current.replace(Regex(""","autoCompactWindow":\d+"""), "")
            val newer = current.replace("{", """{"added":1,""")
            val empty = current.replace("200000", "\"\"")
            listOf(older, newer, empty).forEach { it shouldNotBe current }
            listOf(older, newer, empty, "", "{", "[]", "opus").forEach { argument ->
                exitFile.writeText("")
                run(argument) shouldBe 98
                refusedBecause("Restart the dispatcher")
            }
        }
    }

    test("a session does not start without an intact push guard") {
        listOf<SessionSandbox.() -> Unit>(
            { variables -= "DISPATCH_PUSH_GUARD" },
            { variables["DISPATCH_PUSH_GUARD"] = "" },
            { variables["DISPATCH_PUSH_GUARD"] = "/nonexistent" },
            { guard.resolve("hooks/pre-push").deleteExisting() },
            { guard.resolve("hooks/pre-push").apply { deleteExisting() }.createDirectory() },
            { guard.resolve("hooks/pre-push").writeText("#!/bin/sh\n") },
            { guard.resolve("hooks/pre-push").setPosixFilePermissions(PosixFilePermissions.fromString("rw-------")) },
            { guard.resolve("gitconfig").deleteExisting() },
            { variables["GIT_CONFIG_PARAMETERS"] = "'core.hooksPath=/nonexistent'" },
        ).forEach { damage ->
            sessionSandbox {
                damage()
                run() shouldBe 98
                refusedBecause(INACTIVE)
            }
        }
    }

    test("a session does not start if the number of its git settings is unclear") {
        listOf("GIT_CONFIG_COUNT", "DISPATCH_GIT_CONFIG_COUNT").forEach { name ->
            listOf("x", "-1", "1.5", "99999999999").forEach { count ->
                sessionSandbox {
                    variables[name] = count
                    run() shouldBe 98
                    refusedBecause(name)
                }
            }
        }
        sessionSandbox {
            variables["GIT_CONFIG_COUNT"] = "1"
            run() shouldBe 98
            refusedBecause(INACTIVE)
        }
    }

    test("the push guard comes after the git settings of the host") {
        sessionSandbox {
            listOf(null, "", "0").forEach { count ->
                count?.let { variables["GIT_CONFIG_COUNT"] = it }
                run() shouldBe 0
                variablesOfClaude() shouldContainAll
                    mapOf("DISPATCH_GIT_CONFIG_COUNT" to "0", "GIT_CONFIG_COUNT" to "2")
            }
            hostSetting("core.hooksPath", "/x")
            run() shouldBe 0
            pushesToMain(git.folder).isRefused()
        }
    }

    test("the guard of a session replaces that of the session that started it") {
        sessionSandbox {
            hostSetting("user.name", "outer")
            run() shouldBe 0
            val outer = variablesOfClaude()
            outer shouldContainAll mapOf("DISPATCH_GIT_CONFIG_COUNT" to "1", "GIT_CONFIG_COUNT" to "3")
            variables += outer

            run() shouldBe 0

            variablesOfClaude() shouldContainAll mapOf("DISPATCH_GIT_CONFIG_COUNT" to "1", "GIT_CONFIG_COUNT" to "3")
            inSession("git", "config", "user.name").output shouldBe "outer\n"
            inSession("git", "commit", "-q", "--allow-empty", "-m", "inner") shouldBe Outcome(0)
            git.inWorktree("log", "-1", "--format=%s") shouldBe "inner"
            pushesToMain(git.folder).isRefused()

            variables["DISPATCH_GIT_CONFIG_COUNT"] = "9"
            run() shouldBe 0
            variablesOfClaude() shouldContainAll mapOf("DISPATCH_GIT_CONFIG_COUNT" to "3", "GIT_CONFIG_COUNT" to "5")
        }
    }

    listOf("repo", "re[p]o* ?", "re\\po é").forEach { name ->
        test("the push guard covers the whole repository of the ticket and no other one in $name") {
            sessionSandbox({ if (name != "repo") useClone(name) }) {
                run() shouldBe 0
                val clone = git.root.resolve(name)
                val other = git.root.resolve("other")
                git.origin.git("config", "receive.denyCurrentBranch", "ignore")
                git.origin.git("clone", "-q", "${git.origin.folder}", "$other")
                val submodule = listOf("-c", "protocol.file.allow=always", "submodule", "--quiet", "add")
                git.inWorktree(*submodule.toTypedArray(), "${git.origin.folder}", "sub")

                pushesToMain(git.folder).isRefused()
                pushesToMain(clone).isRefused()
                inSession("git", "push", "-q", "origin", "HEAD:refs/heads/$BRANCH").errors shouldBe ""
                listOf(git.folder.resolve("sub"), other).forEach { folder ->
                    inSession("git", "-C", "$folder", "pull", "-q", "--rebase") shouldBe Outcome(0)
                    pushesToMain(folder) shouldBe Outcome(0)
                }
            }
        }
    }

    test("the exit code is recorded even if the reason cannot be written") {
        sessionSandbox {
            files.errors.createDirectory()
            shouldThrow<IOException> { run("") }
            exitFile.readText() shouldBe "98\n"
        }
    }

    test("the engine starts a session detached through the launcher and can read why it did not start") {
        sessionSandbox {
            val engine = Path.of(variables.getValue("DISPATCH_ENGINE"))
            guard.resolve("hooks/pre-push").deleteExisting()
            listOf(job() to "98\n", job().copy(worktree = "${git.root}/missing") to "97\n").forEach { (job, code) ->
                exitFile.deleteIfExists()
                runner.startSession(engine, files, job, emptyMap())
                runBlocking { eventually(60.seconds) { exitFile.readText() shouldBe code } }
            }
            errors() shouldContain INACTIVE
            files.base.resolveSibling("job-wrapper.log").readText() shouldBe ""
        }
    }

    test("the launcher without a job does not start a session") {
        sessionSandbox {
            val launcher = "${variables["DISPATCH_ENGINE"]}/bin/dispatch"
            val words = listOf(launcher, "--session", "${files.base}", "$exitFile")
            runner.run(Command(words)) shouldBe Outcome(98)
            refusedBecause("Restart the dispatcher")
        }
    }

    test("a missing claude is an exit code and not a session that did not start") {
        sessionSandbox {
            claude = "exec no-such-program-of-dispatch"
            run() shouldBe 127
            exitFile.readText() shouldBe "127\n"
            variablesOfClaude() shouldNotContainKey "ANTHROPIC_API_KEY"
        }
    }
})
