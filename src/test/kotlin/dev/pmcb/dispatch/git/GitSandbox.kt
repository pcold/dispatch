package dev.pmcb.dispatch.git

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.TestRepository
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.process.ProcessRunner
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createParentDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.moveTo
import kotlin.io.path.writeText

internal const val BRANCH = "dispatch/abc-1-fix-the-thing"

@OptIn(ExperimentalPathApi::class)
internal class GitSandbox : AutoCloseable {
    val ticket = Ticket("ABC-1", "Fix the thing\n\nText\n")
    val root: Path = createTempDirectory("dispatch-test").toRealPath()
    val origin = TestRepository(root.resolve("origin"))
    val repository = TestRepository(root.resolve("repo"))
    var beforeCommand: (List<String>) -> Unit = {}
    val runner =
        object : ProcessRunner {
            override fun run(command: Command): Outcome {
                beforeCommand(command.words)
                return repository.runner.run(command)
            }
        }
    private val texts = mutableMapOf<Setting<*>, String>()
    val folder: Path get() = Path.of(texts.getValue(Setting.WORKTREE_ROOT)).resolve("abc-1")

    init {
        set(Setting.REPO_DIR, "${repository.folder}")
        set(Setting.WORKTREE_ROOT, "$root/wt")
        origin.write(".gitignore", "*.log\n")
        commitToMain("shared", "base\n")
        repository.git("remote", "add", "origin", "${origin.folder}")
        repository.git("fetch", "-q", "origin")
        repository.git("reset", "-q", "--hard", "origin/main")
    }

    fun set(setting: Setting<*>, text: String) {
        texts[setting] = text
    }

    val settings: Settings get() = Settings(texts.toMap())

    private fun reader() = WorktreeReader(runner, settings)

    fun readAll(vararg tickets: Ticket): Observation = reader().read(tickets.toList())

    fun read(ticket: Ticket = this.ticket): TicketCheckout =
        (readAll(ticket) as Observation.Seen).checkouts.getValue(ticket.id)

    fun prepare(ticket: Ticket = this.ticket): PrepareResult =
        WorktreeOperations(runner, settings).prepare(ticket)

    fun merge(ticket: Ticket = this.ticket): MergeResult =
        WorktreeOperations(runner, settings).mergeBase(ticket)

    fun inWorktree(vararg arguments: String): String = repository.gitIn(folder, *arguments)

    fun write(file: String, text: String) = folder.resolve(file).createParentDirectories().writeText(text)

    fun commit(file: String, text: String): String {
        write(file, text)
        inWorktree("add", "-f", file)
        inWorktree("commit", "-q", "-m", "work")
        return inWorktree("rev-parse", "HEAD")
    }

    fun push() = inWorktree("push", "-q", "origin", "HEAD:refs/heads/$BRANCH")

    fun commitToMain(file: String, text: String?): String {
        origin.write(file, text)
        origin.git("add", "-A", "-f")
        origin.git("commit", "-q", "-m", "main")
        return origin.git("rev-parse", "main")
    }

    fun releaseBranch(name: String): String {
        origin.git("checkout", "-q", "-b", name)
        origin.write("release", "")
        origin.commit()
        val head = origin.git("rev-parse", "HEAD")
        origin.git("checkout", "-q", "main")
        repository.git("fetch", "-q", "origin")
        set(Setting.BASE_BRANCH, name)
        return head
    }

    fun forgetWorktree() {
        repository.git("worktree", "remove", "--force", "$folder")
        repository.git("branch", "-D", BRANCH)
    }

    fun disconnect() {
        origin.folder.moveTo(root.resolve("gone"))
    }

    override fun close() = root.deleteRecursively()
}

internal fun gitSandbox(test: GitSandbox.() -> Unit) = GitSandbox().use(test)
