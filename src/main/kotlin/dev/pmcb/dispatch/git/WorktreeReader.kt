package dev.pmcb.dispatch.git

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.process.ProcessRunner
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile

private const val STATUS_PREFIX = 3
private const val HEADS = "refs/heads/"
private val noCommit = Regex("0+")

internal class WorktreeReader(private val runner: ProcessRunner, private val settings: Settings) {
    private val repository = Git(runner, settings[Setting.REPO_DIR])
    private val prefix = settings[Setting.BRANCH_PREFIX]

    fun read(tickets: List<Ticket>): Observation =
        ifGitFails(::TemporaryFailure) {
            val worktrees = registeredWorktrees()
            val local = localBranches()
            val origin = originBranches()
            Observation.Seen(tickets.associate { it.id to checkoutOf(it, worktrees, local, origin) })
        }

    private fun checkoutOf(
        ticket: Ticket,
        worktrees: Map<Path, Registration>,
        local: Map<String, String>,
        origin: Map<String, String>,
    ): TicketCheckout {
        val folder = settings[Setting.WORKTREE_ROOT].resolve(keyOf(ticket.id))
        val registration = worktrees[folder.canonical()]
        val branch = branchOf(ticket, registration, local.keys, origin.keys)
        val isOwn = registration != null && branch in local && isWorktreeOfRepository(folder)
        val worktree =
            when {
                !folder.exists(NOFOLLOW_LINKS) -> Worktree.Missing(registration?.head?.takeUnless(::isOnAnyRef))
                isOwn -> inspect(folder, registration)
                else -> Worktree.Foreign
            }
        val localHead = local[branch]
        val worktreeHead = registration?.head ?: localHead
        val unpushed = worktreeHead?.let { countUnpushed(localHead ?: it, it) } ?: 0
        return TicketCheckout(folder, worktree, branch, localHead, origin[branch], unpushed)
    }

    private fun branchOf(ticket: Ticket, worktree: Registration?, local: Set<String>, origin: Set<String>): String? {
        val start = "$prefix/${keyOf(ticket.id)}-"
        val preferred = listOfNotNull(worktree?.branch, ticket.text?.let { branchName(prefix, ticket.id, it) })
        val find = { names: Set<String> -> (preferred.filter(names::contains) + names).find { it.startsWith(start) } }
        return find(local) ?: find(origin)
    }

    private fun isWorktreeOfRepository(folder: Path): Boolean {
        fun repositoryOf(git: Git) = git.attempt("rev-parse", "--path-format=absolute", "--git-common-dir").output
        return folder.resolve(".git").isRegularFile() && repositoryOf(Git(runner, folder)) == repositoryOf(repository)
    }

    private fun inspect(folder: Path, registration: Registration): Worktree {
        val git = Git(runner, folder)
        val status = git.attempt("--no-optional-locks", "status", "--porcelain", "-z", "--no-renames", "-unormal")
        if (!status.succeeded) return Worktree.Damaged(status.errors.trim())
        val changes = status.output.split('\u0000').filter { it.isNotEmpty() }.map { it.drop(STATUS_PREFIX) }
        return Worktree.Created(registration.branch, registration.head, changes)
    }

    private fun countUnpushed(branchHead: String, worktreeHead: String): Int =
        repository.read("rev-list", "--count", branchHead, worktreeHead, "--not", "--remotes").trim().toInt()

    private fun isOnAnyRef(head: String): Boolean =
        repository.read("rev-list", "--count", head, "--not", "--branches", "--remotes", "--tags").trim() == "0"

    private fun registeredWorktrees(): Map<Path, Registration> =
        repository.read("worktree", "list", "--porcelain", "-z").split("\u0000\u0000").drop(1)
            .filter { it.isNotEmpty() }
            .associate { record ->
                val values = record.split('\u0000').associate { it.substringBefore(' ') to it.substringAfter(' ') }
                val head = values["HEAD"]?.takeUnless(noCommit::matches)
                Path.of(values.getValue("worktree")).canonical() to
                    Registration(values["branch"]?.removePrefix(HEADS), head)
            }

    private fun localBranches(): Map<String, String> =
        repository.read("for-each-ref", "--sort=-committerdate", "--format=%(objectname) %(refname)", "$HEADS$prefix")
            .headsByBranch(' ')

    private fun originBranches(): Map<String, String> =
        repository.read("ls-remote", "origin", "$HEADS$prefix/*").headsByBranch('\t')

    private data class Registration(val branch: String?, val head: String?)
}

private fun String.headsByBranch(separator: Char): Map<String, String> =
    lines().filter { it.isNotEmpty() }
        .associate { it.substringAfter("$separator$HEADS") to it.substringBefore(separator) }

private fun Path.canonical(): Path = if (exists()) toRealPath() else (parent?.canonical() ?: this).resolve(fileName)
