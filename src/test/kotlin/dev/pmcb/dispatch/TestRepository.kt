package dev.pmcb.dispatch

import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.SystemProcessRunner
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createParentDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.writeText

class TestRepository(val folder: Path) {
    val runner =
        SystemProcessRunner(
            mapOf(
                "PATH" to System.getenv("PATH"),
                "HOME" to "$folder/no-home",
                "JAVA_HOME" to System.getProperty("java.home"),
                "GIT_CONFIG_NOSYSTEM" to "1",
                "GIT_AUTHOR_NAME" to "t",
                "GIT_AUTHOR_EMAIL" to "t@example.com",
                "GIT_COMMITTER_NAME" to "t",
                "GIT_COMMITTER_EMAIL" to "t@example.com",
            ),
        )

    init {
        folder.createDirectories()
        git("init", "-q")
        git("symbolic-ref", "HEAD", "refs/heads/main")
    }

    fun git(vararg arguments: String): String = gitIn(folder, *arguments)

    fun gitIn(directory: Path, vararg arguments: String): String {
        val outcome = runner.run(Command(listOf("git", "-C", "$directory") + arguments))
        check(outcome.succeeded) { outcome.errors }
        return outcome.output.trim()
    }

    fun write(file: String, text: String?) {
        val path = folder.resolve(file).createParentDirectories()
        if (text == null) path.deleteIfExists() else path.writeText(text)
    }

    fun commit() {
        git("add", "-A")
        git("commit", "-q", "--allow-empty", "-m", "change")
    }
}
