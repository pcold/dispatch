package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.Run
import dev.pmcb.dispatch.git.BRANCH
import dev.pmcb.dispatch.git.GitSandbox
import dev.pmcb.dispatch.git.gitSandbox
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.createParentDirectories
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText

const val GONE = "0000000000000000000000000000000000000000"

internal class PushSandbox(val git: GitSandbox) {
    val guard: Path = git.root.resolve("d/push-guard/ABC-1").createDirectories()
    val pushes: Path = guard.resolve("pushes")
    val refused: Path = guard.resolve("refused")
    private val hookLog = git.root.resolve("hook.log")
    val projectHook: Path = git.root.resolve("repo/.git/hooks/pre-push")
    val environment =
        mutableMapOf(
            "PATH" to System.getenv("PATH"),
            "DISPATCH_BASE_BRANCH" to "main",
            "DISPATCH_CI_CAP" to "10",
            "DISPATCH_PUSH_GUARD" to "$guard",
        )

    init {
        git.prepare()
    }

    fun commit(text: String): String = git.commit("file", text)

    fun push(head: String, command: String = "git push"): Run = pushRefs(line(head), command = command)

    fun pushRefs(vararg lines: String, command: String = "git push", url: String = "${git.origin.folder}"): Run {
        val errors = ByteArrayOutputStream()
        val hook = PrePush(git.repository.runner, environment, git.folder, PrintStream(errors))
        val push = Push(command, projectHook, "origin", url, lines.joinToString("") { "$it\n" })
        return Run(hook.run(push), errors.toString())
    }

    fun projectHook(script: String, mode: String = "rwx------") {
        projectHook.createParentDirectories().writeText("#!/bin/sh\nexec >> '$hookLog' 2>&1\n$script\n")
        projectHook.setPosixFilePermissions(PosixFilePermissions.fromString(mode))
    }

    fun counted(): List<String> = if (pushes.exists()) pushes.readLines() else emptyList()

    fun hooked(): String = hookLog.readText()
}

fun line(head: String, remote: String = "refs/heads/$BRANCH", local: String = "HEAD") = "$local $head $remote $GONE"

internal fun pushSandbox(test: PushSandbox.() -> Unit) = gitSandbox { PushSandbox(this).test() }
