package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.git.Git
import dev.pmcb.dispatch.process.ProcessRunner
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.isExecutable
import kotlin.io.path.isRegularFile
import kotlin.io.path.moveTo
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText

private val hooks =
    listOf(
        "applypatch-msg", "pre-applypatch", "post-applypatch", "pre-commit", "pre-merge-commit", "prepare-commit-msg",
        "commit-msg", "post-commit", "pre-rebase", "post-checkout", "post-merge", "pre-push", "pre-auto-gc",
        "post-rewrite", "sendemail-validate",
    )
private val frequentHooks = listOf("post-index-change", "reference-transaction")
private val script by lazy {
    checkNotNull(PushGuard::class.java.getResource("/push-guard-hook.sh")) { "no hook" }.readText()
}

internal fun isPushGuard(hook: Path): Boolean =
    hook.isRegularFile() && hook.isExecutable() && hook.readText() == script

internal class PushGuard(private val runner: ProcessRunner, home: Path, ticket: String) {
    private val folder = home.resolve("push-guard").resolve(ticket)

    fun install(worktree: Path) {
        val git = Git(runner, worktree)
        val installed = folder.resolve("hooks").createDirectories()
        val config = "${folder.resolve("gitconfig")}"
        git.read("config", "-f", config, "--replace-all", "core.hooksPath", "$installed")
        git.read("config", "-f", config, "--replace-all", "push.default", "simple")
        val ofProject = worktree.resolve(git.read("rev-parse", "--git-path", "hooks").removeSuffix("\n"))
        val needed = hooks + frequentHooks.filter { ofProject.resolve(it).isExecutable() }
        needed.map(installed::resolve).filterNot(::isPushGuard).forEach(::replace)
    }

    @OptIn(ExperimentalPathApi::class)
    fun remove() = folder.deleteRecursively()

    private fun replace(hook: Path) {
        val copy = folder.resolve("hook.tmp")
        copy.writeText(script)
        copy.setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
        copy.moveTo(hook, ATOMIC_MOVE)
    }
}
