package dev.pmcb.dispatch.git

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.process.ProcessRunner
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlin.io.path.exists

private const val NO_MATCHING_REF = 2

internal class WorktreeOperations(private val runner: ProcessRunner, private val settings: Settings) {
    private val repository = Git(runner, settings[Setting.REPO_DIR])
    private val reader = WorktreeReader(runner, settings)
    private val base = "origin/${settings[Setting.BASE_BRANCH]}"

    fun prepare(ticket: Ticket): PrepareResult {
        val text = ticket.text
        if (text.isNullOrEmpty()) return Stuck(StuckReason.NO_TICKET_FILE)
        val checkout =
            when (val observation = reader.read(listOf(ticket))) {
                is TemporaryFailure -> return observation
                is Observation.Seen -> observation.checkouts.getValue(ticket.id)
            }
        val branch = checkout.branch ?: branchName(settings[Setting.BRANCH_PREFIX], ticket.id, text)
        return when (val worktree = checkout.worktree) {
            Worktree.Foreign -> Stuck(StuckReason.OTHER_DIRECTORY, "${checkout.folder}")
            is Worktree.Damaged -> Stuck(StuckReason.NO_WORKTREE, worktree.message)
            is Worktree.Created -> trackOwnBranch(Ready(branch, checkout.folder))
            is Worktree.Missing ->
                ifGitFails(::TemporaryFailure) {
                    create(checkout, worktree.registration, Ready(branch, checkout.folder))
                }
        }
    }

    private fun create(checkout: TicketCheckout, stale: Registration?, ready: Ready): PrepareResult {
        val folder = "${ready.folder}"
        repository.fetch()
        if (ready.folder.exists(NOFOLLOW_LINKS)) return Stuck(StuckReason.OTHER_DIRECTORY, folder)
        val isNew = checkout.localHead == null && checkout.originHead == null
        if (isNew && !isBaseOnOrigin()) return Stuck(StuckReason.NO_WORKTREE, "$base does not exist")
        stale?.let(::forget)?.let { return it }
        val start = "refs/remotes/${if (checkout.originHead == null) base else "origin/${ready.branch}"}"
        val added =
            if (checkout.localHead == null) {
                repository.attempt("worktree", "add", "-q", "--no-track", "-b", ready.branch, folder, start)
            } else {
                repository.attempt("worktree", "add", "-q", folder, ready.branch)
            }
        return if (added.succeeded) trackOwnBranch(ready) else Stuck(StuckReason.NO_WORKTREE, added.errors.trim())
    }

    private fun isBaseOnOrigin(): Boolean {
        val branch = "refs/heads/${settings[Setting.BASE_BRANCH]}"
        val listed = repository.attempt("ls-remote", "--exit-code", "origin", branch)
        return listed.exitCode != NO_MATCHING_REF && listed.orThrow("ls-remote").succeeded
    }

    fun remove(ticket: Ticket): RemoveResult =
        ifGitFails(::TemporaryFailure) {
            val before = checkoutOf(ticket)
            val refusal =
                when (val worktree = before.worktree) {
                    Worktree.Foreign -> null
                    is Worktree.Missing -> worktree.registration?.let(::forget)
                    is Worktree.Damaged -> Stuck(StuckReason.NO_WORKTREE, worktree.message)
                    is Worktree.Created ->
                        forget(Registration("${before.folder}", worktree.branch, worktree.head), "worktree")
                }
            refusal ?: Removed(keptBranchOf(checkoutOf(ticket)))
        }

    private fun checkoutOf(ticket: Ticket): TicketCheckout =
        when (val observation = reader.read(listOf(ticket))) {
            is TemporaryFailure -> throw GitFailure(observation.message)
            is Observation.Seen -> observation.checkouts.getValue(ticket.id)
        }

    private fun keptBranchOf(checkout: TicketCheckout): String? {
        val branch = checkout.branch.takeIf { checkout.localHead != null } ?: return null
        if (checkout.unpushed > 0) return branch
        repository.read("branch", "-q", "-D", branch)
        return null
    }

    private fun forget(stale: Registration, kind: String = "deleted worktree"): Stuck? {
        if (stale.head != null && !isOnAnyRef(stale.head)) {
            return Stuck(StuckReason.NO_WORKTREE, "only the $kind has commit ${stale.head}")
        }
        val removed = repository.attempt("-c", "status.showUntrackedFiles=normal", "worktree", "remove", stale.path)
        return if (removed.succeeded) null else Stuck(StuckReason.NO_WORKTREE, removed.errors.trim())
    }

    private fun isOnAnyRef(commit: String): Boolean =
        repository.read("rev-list", "--count", commit, "--not", "--branches", "--remotes", "--tags").trim() == "0"

    private fun trackOwnBranch(ready: Ready): PrepareResult =
        ifGitFails(::TemporaryFailure) {
            val section = "branch.${ready.branch}"
            repository.read("config", "--replace-all", "$section.remote", "origin")
            repository.read("config", "--replace-all", "$section.pushRemote", "origin")
            repository.read("config", "--replace-all", "$section.merge", "refs/heads/${ready.branch}")
            ready
        }

    fun mergeBase(ticket: Ticket): MergeResult {
        val checkout =
            when (val observation = reader.read(listOf(ticket))) {
                is TemporaryFailure -> return observation
                is Observation.Seen -> observation.checkouts.getValue(ticket.id)
            }
        val branch = checkout.branch ?: return TicketWaits("${ticket.id} has no branch")
        val worktree = checkout.worktree as? Worktree.Created
        if (worktree?.branch != branch) return TicketWaits("${checkout.folder} is not a worktree on $branch")
        return ifGitFails(::TemporaryFailure) {
            repository.fetch()
            if (isBaseOnOrigin()) {
                ifGitFails(::TicketWaits) { mergeInto(Ready(branch, checkout.folder)) }
            } else {
                TicketWaits("$base does not exist")
            }
        }
    }

    private fun mergeInto(ready: Ready): MergeResult {
        val git = Git(runner, ready.folder)
        val ours = git.read("rev-parse", "--verify", "refs/heads/${ready.branch}").trim()
        val theirs = git.read("rev-parse", "--verify", "refs/remotes/$base").trim()
        val counts = git.read("rev-list", "--left-right", "--count", "$ours...$theirs").trim()
        if (counts.endsWith("\t0")) return ready
        if (counts.startsWith("0\t")) return moveTo(theirs, ready)
        val merged = git.attempt("merge-tree", "--write-tree", "-z", "--name-only", "--no-messages", ours, theirs)
        if (merged.exitCode == 1) return Conflict(merged.output.split('\u0000').filter { it.isNotEmpty() }.drop(1))
        val tree = merged.orThrow("merge-tree").output.trim('\u0000')
        val message = "Merge remote-tracking branch '$base' into ${ready.branch}"
        val commit = git.read("commit-tree", tree, "-p", ours, "-p", theirs, "-m", message).trim()
        return moveTo(commit, ready)
    }

    private fun moveTo(commit: String, ready: Ready): MergeResult {
        val git = Git(runner, ready.folder)
        val isOnBranch = git.attempt("symbolic-ref", "-q", "HEAD").output.trim() == "refs/heads/${ready.branch}"
        if (!isOnBranch) return TicketWaits("${ready.folder} is not on ${ready.branch}")
        git.read("merge", "-q", "--ff-only", "--no-autostash", "--no-overwrite-ignore", commit)
        return ready
    }
}
