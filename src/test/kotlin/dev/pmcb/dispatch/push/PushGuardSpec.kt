package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.git.BRANCH
import dev.pmcb.dispatch.git.GitFailure
import dev.pmcb.dispatch.git.GitSandbox
import dev.pmcb.dispatch.git.gitSandbox
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.Outcome
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createParentDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.isExecutable
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText

private val slow = listOf("post-index-change", "reference-transaction")

private fun script(path: Path, text: String) {
    path.createParentDirectories().writeText("#!/bin/sh\n$text\n")
    path.setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
}

private val GitSandbox.guard: Path get() = root.resolve("d/push-guard/ABC-1")
private val GitSandbox.hooks: List<String> get() = guard.resolve("hooks").listDirectoryEntries().map { it.name }

private fun GitSandbox.install() = PushGuard(repository.runner, root.resolve("d"), "ABC-1").install(folder)

private fun GitSandbox.session(vararg arguments: String): Outcome {
    val common = "${repository.folder}/.git"
    val launcher = Path.of(checkNotNull(System.getProperty("launcher")))
    val environment =
        mapOf(
            "GIT_CONFIG_COUNT" to "2",
            "GIT_CONFIG_KEY_0" to "includeIf.gitdir:$common.path",
            "GIT_CONFIG_VALUE_0" to "$guard/gitconfig",
            "GIT_CONFIG_KEY_1" to "includeIf.gitdir:$common/worktrees/*.path",
            "GIT_CONFIG_VALUE_1" to "$guard/gitconfig",
            "DISPATCH_GIT_CONFIG_COUNT" to "0",
            "DISPATCH_ENGINE" to "${launcher.parent.parent}",
            "DISPATCH_BASE_BRANCH" to "main",
            "DISPATCH_GH_REPO" to "example-owner/example-repo",
            "DISPATCH_PUSH_GUARD" to "$guard",
            "DISPATCH_REVIEWS" to "$root/ABC-1.reviews",
        )
    return repository.runner.run(Command(listOf("git", "-C", "$folder") + arguments, environment))
}

class PushGuardSpec : FunSpec({
    test("git runs the guard and the hooks of the project in a session") {
        gitSandbox {
            prepare()
            install()
            script(repository.folder.resolve(".git/hooks/commit-msg"), "echo hooked >> \"$1\"")
            script(repository.folder.resolve(".git/hooks/pre-push"), "echo \"project $1\"")

            session("commit", "-q", "--allow-empty", "-m", "work") shouldBe Outcome(0)

            inWorktree("log", "-1", "--format=%s") shouldBe "work hooked"
            session("config", "push.default").output shouldBe "simple\n"
            session("push", "-q", "origin", "HEAD^{/work}:main").let { push ->
                push.succeeded shouldBe false
                push.errors shouldContain "dispatch: refused to push to main. Push to the ticket's own branch.\n"
            }
            session("push", "-q", "--dry-run", "origin", "HEAD:refs/heads/$BRANCH") shouldBe
                Outcome(0, errors = "project origin\n")
        }
    }

    test("the distribution has the script of the local review") {
        val launcher = Path.of(checkNotNull(System.getProperty("launcher")))
        launcher.parent.parent.resolve("local-review.mjs").readText() shouldBe Path.of("local-review.mjs").readText()
    }

    test("each launch repairs the hooks and keeps the counts") {
        gitSandbox {
            prepare()
            install()
            val hook = guard.resolve("hooks/pre-push")
            val installed = hook.readText()
            guard.resolve("pushes").writeText("a\n")
            listOf<() -> Unit>(
                { hook.writeText("#!/bin/sh\n") },
                { hook.writeText(Path.of("git-hook.sh").readText()) },
                { hook.setPosixFilePermissions(PosixFilePermissions.fromString("rw-------")) },
                { hook.deleteExisting() },
                { repository.git("config", "-f", "$guard/gitconfig", "--add", "core.hooksPath", "/other") },
            ).forEach { damage ->
                damage()
                install()
                hook.readText() shouldBe installed
                hook.isExecutable() shouldBe true
                session("rev-parse", "--git-path", "hooks").output shouldBe "$guard/hooks\n"
            }
            guard.resolve("pushes").readText() shouldBe "a\n"
        }
    }

    test("a slow hook is installed only for a project that has it") {
        gitSandbox {
            prepare()
            script(repository.folder.resolve(".git/hooks/post-index-change"), "true")
            install()
            hooks shouldContain "post-index-change"
            hooks shouldNotContain "reference-transaction"
        }
        gitSandbox {
            prepare()
            repository.git("config", "core.hooksPath", ".hooks")
            slow.forEach { script(folder.resolve(".hooks/$it"), "true") }
            install()
            hooks.filter { it in slow }.sorted() shouldBe slow
        }
    }

    test("a guard that cannot be installed is an error") {
        gitSandbox {
            prepare()
            install()
            guard.resolve("gitconfig").writeText("[")
            shouldThrow<GitFailure> { install() }
        }
    }
})
