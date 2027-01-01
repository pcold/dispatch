package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.git.BRANCH
import dev.pmcb.dispatch.git.GitFailure
import dev.pmcb.dispatch.git.GitSandbox
import dev.pmcb.dispatch.git.gitSandbox
import dev.pmcb.dispatch.github.listPage
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.Outcome
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import kotlin.io.path.createDirectory
import kotlin.io.path.createParentDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.isExecutable
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readLines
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

private fun GitSandbox.session(vararg arguments: String, changes: Map<String, String> = emptyMap()): Outcome {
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
            "DISPATCH_PUSH_GUARD" to "$guard",
            "DISPATCH_GH_REPO" to "example-owner/example-repo",
            "LINEAR_API_KEY" to "",
            "PATH" to "$root/bin:${System.getenv("PATH")}",
        )
    script(root.resolve("bin/gh"), "echo '${listPage()}'")
    return repository.runner.run(Command(listOf("git", "-C", "$folder") + arguments, environment + changes))
}

class PushGuardSpec : FunSpec({
    test("git runs the guard and the hooks of the project in a session") {
        gitSandbox {
            prepare()
            install()
            script(repository.folder.resolve(".git/hooks/commit-msg"), "echo hooked >> \"$1\"")
            script(repository.folder.resolve(".git/hooks/pre-push"), "echo \"project $1\" >&2")

            session("commit", "-q", "--allow-empty", "-m", "work") shouldBe Outcome(0)

            inWorktree("log", "-1", "--format=%s") shouldBe "work hooked"
            session("config", "push.default").output shouldBe "simple\n"
            session("push", "-q", "origin", "HEAD^{/work}:main").let { push ->
                push.succeeded shouldBe false
                push.errors shouldContain "dispatch: refused to push to main. Push to the ticket's own branch.\n"
            }
            session("push", "-q", "--dry-run", "origin", "HEAD:refs/heads/$BRANCH") shouldBe
                Outcome(0, errors = "project origin\n")
            guard.resolve("pushes").exists() shouldBe false
            session("push", "-q") shouldBe Outcome(0, errors = "project origin\n")
            guard.resolve("pushes").readText() shouldBe inWorktree("rev-parse", "HEAD") + "\n"

            repository.git("config", "core.hooksPath", ".hooks")
            script(folder.resolve(".hooks/commit-msg"), "echo relative >> \"$1\"")
            session("commit", "-q", "--allow-empty", "-m", "work") shouldBe Outcome(0)
            inWorktree("log", "-1", "--format=%s") shouldBe "work relative"
        }
    }

    test("the output of the hook of the project reaches the session") {
        gitSandbox {
            prepare()
            install()
            script(repository.folder.resolve(".git/hooks/pre-push"), "echo output; echo error >&2")

            val push = session("push", "-q", "origin", "HEAD:refs/heads/$BRANCH")

            push.succeeded shouldBe true
            (push.output + push.errors).lines() shouldContainAll listOf("output", "error")
        }
    }

    test("a hook that lacks its settings refuses the push") {
        gitSandbox {
            prepare()
            install()
            val count = "DISPATCH_GIT_CONFIG_COUNT"
            listOf(count to "", count to "x", "DISPATCH_ENGINE" to "").forEach {
                session("push", "-q", "origin", "HEAD:refs/heads/$BRANCH", changes = mapOf(it)).succeeded shouldBe false
            }
            origin.git("for-each-ref", "refs/heads/$BRANCH") shouldBe ""
        }
    }

    test("two pushes at once cannot both use the last push") {
        gitSandbox {
            prepare()
            install()
            val there = root.resolve("there").createDirectory()
            val bothAreThere = "[ \"$(ls '$there' | wc -l)\" -ge 2 ]"
            val wait = "n=0; until $bothAreThere; do n=$((n + 1)); [ \$n -lt 300 ] || exit 1; sleep 0.1; done"
            script(repository.folder.resolve(".git/hooks/pre-push"), ": > '$there'/$$; $wait")
            val cap = mapOf("DISPATCH_CI_CAP" to "1")
            val heads = listOf("one", "two").map { it to commit("file", it) }

            val pushes =
                heads.map { (name, head) ->
                    CompletableFuture.supplyAsync {
                        session("push", "-q", "origin", "$head:refs/heads/dispatch/abc-1-$name", changes = cap)
                    }
                }.map { it.join() }

            pushes.count { it.succeeded } shouldBe 1
            pushes.first { !it.succeeded }.errors shouldContain "the ticket has used its 1 pushes (CI_CAP)"
            guard.resolve("pushes").readLines().size shouldBe 1
            guard.resolve("refused").readText() shouldBe "of CI_CAP=1\n"
        }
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
