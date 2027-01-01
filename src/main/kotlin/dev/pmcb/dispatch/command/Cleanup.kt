package dev.pmcb.dispatch.command

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.git.Removed
import dev.pmcb.dispatch.git.Stuck
import dev.pmcb.dispatch.git.TemporaryFailure
import dev.pmcb.dispatch.git.Ticket
import dev.pmcb.dispatch.git.TicketCheckout
import dev.pmcb.dispatch.git.Worktree
import dev.pmcb.dispatch.git.WorktreeOperations
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.orNull
import dev.pmcb.dispatch.observed.ObservedTicket
import dev.pmcb.dispatch.observed.ticketId
import dev.pmcb.dispatch.push.PushGuard
import dev.pmcb.dispatch.refuse
import dev.pmcb.dispatch.state.CleanedUp
import dev.pmcb.dispatch.state.Review
import dev.pmcb.dispatch.state.TicketState
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.PrintStream

private const val MILLISECONDS = 1000.0
private val json = Json { explicitNulls = false }

@Serializable
private data class LocalReview(
    val ticket: String,
    val time: Double?,
    val head: String,
    val verdict: String?,
    val defects: Int,
    val model: String?,
    val findings: String,
    val old: Boolean = false,
)

internal class Cleanup(private val engine: Engine, private val output: PrintStream) {
    private val settings = engine.settings
    private val home = settings[Setting.DISPATCH_HOME]
    private val isLinearKnown = settings[Setting.LINEAR_API_KEY] != null

    fun run(argument: String) {
        val none = "no state for ticket '$argument'"
        val ticket = ticketId(argument, settings[Setting.LINEAR_TEAM]) ?: refuse(none)
        val failure = "$ticket: could not clean up"
        val observed = engine.observe(listOf(ticket)).tickets.getValue(ticket)
        val session = observed.session.orRefuse(failure)
        if (session?.isOver == false) refuse("$ticket is still running")
        val checkout = observed.checkout.orRefuse(failure)
        val pull = observed.pull.orRefuse(failure)
        observed.recorded.orRefuse(failure)
        val pulls = engine.pullsOf(ticket, pull).orRefuse(failure)
        if (pulls.isEmpty() && !isLinearKnown) refuse("$failure: LINEAR_API_KEY is missing")
        val history = engine.store.reviewsOf(ticket, isRecording = false).orRefuse(failure)
        val withReviews = engine.store.pullsWithReviewsOf(ticket).orRefuse(failure)
        val state = engine.store.read(ticket, (pulls + withReviews).distinct()).orRefuse(failure)
        if (state.damaged.isNotEmpty()) refuse("$failure: damaged record: ${state.damaged.joinToString(" ")}")
        val own = engine.store.read(ticket, pulls).orRefuse(failure)
        val isRecorded = !isLinearKnown || history.reviews.isNotEmpty() || own.cleanedUp() != own
        if (!checkout.hasWork && session == null && !isRecorded) refuse(none)

        removeWorktree(ticket, observed, checkout)
        if (pull != null && engine.store.show(pull.content, TicketState()) is Answer.Missing) {
            val status = "the commit status dispatch/state, which still says that the ticket is parked"
            output.println("$ticket: could not end $status")
        }
        PushGuard(engine.runner, home, ticket).remove()
        keepLocalReviews(ticket, state)
        if (isRecorded) {
            engine.store.write(ticket, pulls, listOf(CleanedUp(head = null)))
                .orRefuse("$ticket: could not remove the records")
        }
        engine.sessions.remove(ticket)
        engine.log("$ticket: cleaned up")
    }

    private fun removeWorktree(ticket: String, observed: ObservedTicket, checkout: TicketCheckout) {
        val operations = WorktreeOperations(engine.runner, settings)
        when (val result = operations.remove(Ticket(ticket, observed.text.orNull()?.raw))) {
            is TemporaryFailure -> refuse("$ticket: could not clean up: ${result.message}")
            is Stuck -> refuse("$ticket: worktree left in place: ${checkout.folder}: ${result.detail}")
            is Removed ->
                result.keptBranch?.let {
                    output.println("$ticket: kept local branch $it because it has unpushed commits")
                }
        }
    }

    private fun keepLocalReviews(ticket: String, state: TicketState) {
        val file = home.resolve("local-reviews.jsonl").toFile()
        val lines = state.pastReviews.toLines(ticket, isOld = true) + state.reviews.toLines(ticket, isOld = false)
        val before = if (file.exists()) file.readText() else ""
        val news = lines - before.lines().toSet()
        val start = if (before.isEmpty() || before.endsWith("\n")) "" else "\n"
        if (!isLinearKnown) output.println("$ticket: reviews on Linear still count without LINEAR_API_KEY")
        if (news.isNotEmpty()) file.appendText(news.joinToString("", start) { "$it\n" })
    }
}

private val TicketCheckout.hasWork: Boolean
    get() = localHead != null || (worktree != Worktree.Foreign && worktree != Worktree.Missing(null))

private fun List<Review>.toLines(ticket: String, isOld: Boolean): List<String> =
    filter { it.ci == null }.map { json.encodeToString(it.toLocalReview(ticket, isOld = isOld)) }

private fun Review.toLocalReview(ticket: String, isOld: Boolean): LocalReview {
    val time = at?.let { it.toEpochMilliseconds() / MILLISECONDS }
    return LocalReview(ticket, time, head, verdict, defects, model, text, old = isOld)
}
