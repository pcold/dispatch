package dev.pmcb.dispatch.command

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.git.TicketCheckout
import dev.pmcb.dispatch.git.keyOf
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.GitHubReader
import dev.pmcb.dispatch.github.flatMap
import dev.pmcb.dispatch.github.orNull
import dev.pmcb.dispatch.observed.ObservedTicket
import dev.pmcb.dispatch.observed.TicketStatus
import dev.pmcb.dispatch.observed.ticketId
import dev.pmcb.dispatch.state.ReviewHistory
import java.io.PrintStream
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

private const val SHOWN_REVIEWS = 5
private val gap = Regex("""\s+""")

internal class Status(private val engine: Engine, private val errors: PrintStream) {
    private val settings = engine.settings
    private val team = settings[Setting.LINEAR_TEAM]

    fun lines(): List<String> {
        if (settings[Setting.LINEAR_API_KEY] == null) {
            errors.println("dispatch: LINEAR_API_KEY is missing, so holds and parks on Linear do not show")
        }
        val queue = queueLines()
        val sessions = engine.sessions.read().orNull("read the sessions")
        val listed = queue.mapNotNull { ticketId(it, team) } + sessions?.own?.keys.orEmpty() + ofWorktrees() + ofPulls()
        val tickets = engine.observe(listed.distinct().sorted()).tickets
        val held = tickets.filter { (id, it) -> it.recorded.orNull("read the records of $id")?.isHeld == true }.keys
        val parked =
            tickets.mapNotNull { (id, ticket) ->
                (ticket.status.orNull() as? TicketStatus.Parked)?.let { "$id (${it.reason})" }
            }
        return listOf(
            "running: ${sessions?.ownSlots ?: "unknown"} of ${settings[Setting.MAX_JOBS]}",
            "queued: ${queue.toWords()}",
            "held: ${held.toWords()}",
            "parked: ${parked.toWords()}",
        ) + tickets.map { (id, ticket) -> lineOf(id, ticket, reviewsOf(id)) }
    }

    private fun reviewsOf(id: String): ReviewHistory? =
        engine.store.reviewsOf(id, isRecording = false)
            .flatMap { history -> history.damage?.let { Answer.Missing(it) } ?: Answer.Known(history) }
            .orNull("read the reviews of $id")

    private fun queueLines(): List<String> {
        val file = settings[Setting.DISPATCH_HOME].resolve("queue.txt")
        val lines = if (file.exists()) file.toFile().readLines() else emptyList()
        return lines.map { it.trim() }.filterNot { it.isEmpty() || it.startsWith("#") }
    }

    private fun ofWorktrees(): List<String> {
        val root = settings[Setting.WORKTREE_ROOT]
        return if (root.isDirectory()) root.listDirectoryEntries().mapNotNull { ticketOfKey(it.name) } else emptyList()
    }

    private fun ofPulls(): List<String> {
        val prefix = "${settings[Setting.BRANCH_PREFIX]}/"
        val pulls = GitHubReader(engine.runner, settings).openPullRequests().orNull("list the open pull requests")
        return pulls.orEmpty().mapNotNull { pull ->
            val words = pull.branch.removePrefix(prefix).split('-')
            val isOwn = pull.branch.startsWith(prefix) && words.size > 2
            if (isOwn) ticketOfKey(words.take(2).joinToString("-")) else null
        }
    }

    private fun ticketOfKey(key: String): String? = ticketId(key, team)?.takeIf { keyOf(it) == key }

    private fun <T> Answer<T>.orNull(purpose: String): T? {
        if (this is Answer.Missing) errors.println("dispatch: could not $purpose: $reason")
        return orNull()
    }
}

private fun lineOf(id: String, ticket: ObservedTicket, history: ReviewHistory?): String {
    val recorded = ticket.recorded.orNull()
    val status = ticket.status
    val running = (status.orNull() as? TicketStatus.Running)?.session
    val attempt = running?.attempt ?: recorded?.attempts?.takeIf { it > 0 }
    val branch = ticket.checkout.orNull()?.let(TicketCheckout::branch) ?: ticket.pull.orNull()?.content?.branch
    val defects = history?.reviews.orEmpty().takeLast(SHOWN_REVIEWS).joinToString(",") { "${it.defects}" }
    val (name, reason) = nameAndReason(status)
    return "$id $name attempt=${attempt ?: ""} pid=${running?.pid ?: ""} branch=${branch.orEmpty()} " +
        "reviews=${history?.count ?: ""} defects=$defects " +
        reason.replace(gap, " ")
}

private fun nameAndReason(status: Answer<TicketStatus>): Pair<String, String> =
    when (status) {
        is Answer.Missing -> "unknown" to status.reason
        is Answer.Known ->
            when (val known = status.value) {
                is TicketStatus.Plain -> known.name.lowercase() to ""
                is TicketStatus.Running -> "running" to ""
                is TicketStatus.Stuck -> "stuck" to known.reason
                is TicketStatus.Parked -> "parked" to known.reason
            }
    }

private fun Iterable<String>.toWords() = joinToString("") { "$it " }
