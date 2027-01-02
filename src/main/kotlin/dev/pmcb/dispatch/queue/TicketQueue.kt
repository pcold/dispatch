package dev.pmcb.dispatch.queue

import dev.pmcb.dispatch.Linear
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.controlCharacter
import dev.pmcb.dispatch.entries
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.GitHubReader
import dev.pmcb.dispatch.github.map
import dev.pmcb.dispatch.observed.answerFrom
import dev.pmcb.dispatch.observed.isTicket
import dev.pmcb.dispatch.orElse
import dev.pmcb.dispatch.replaceText
import dev.pmcb.dispatch.suffix
import java.io.File
import java.io.IOException

private val mark = Regex("@@(TITLE|DESCRIPTION|TICKET)@@")

internal val File.hasText: Boolean get() = isFile && length() > 0

internal class TicketQueue(
    private val linear: Linear,
    private val gitHub: GitHubReader,
    private val settings: Settings,
    private val log: (String) -> Unit,
) {
    private val folder = settings[Setting.DISPATCH_HOME].resolve("tickets")
    private val team = settings[Setting.LINEAR_TEAM]

    fun pull(): Answer<List<String>> =
        answerFrom("the ticket files") { ticketsWithFile() }.map { filed ->
            val ready = readyIssues()
            val tickets = filed + write(ready.filter { it.identifier !in filed })
            val last = ready.map { it.identifier }.filter { it in tickets }
            (filed - last.toSet()) + last
        }

    private fun ticketsWithFile(): List<String> =
        folder.toFile().entries().asSequence()
            .filter { it.extension == "md" && it.hasText }
            .map { it.nameWithoutExtension }
            .filter { isTicket(it, team) }
            .sortedWith(compareBy({ it.length }, { it }))
            .toList()

    private fun readyIssues(): List<ReadyIssue> =
        linear.readyIssues(settings)
            .orElse { reason ->
                logLine("could not ask Linear which issues are ready${suffix(reason)}")
                emptyList()
            }
            .filter { isTicket(it.identifier, team) }

    private fun write(issues: List<ReadyIssue>): List<String> {
        val texts = textsOf(withoutPullRequest(issues)) ?: return emptyList()
        return texts.entries.takeWhile { (ticket, text) -> write(ticket, text) }.map { it.key }
    }

    private fun withoutPullRequest(issues: List<ReadyIssue>): List<ReadyIssue> {
        if (issues.isEmpty()) return issues
        return when (val open = gitHub.openPullRequests()) {
            is Answer.Known -> issues.filter { issue -> open.value.none { it.isOf(issue.identifier) } }
            is Answer.Missing -> {
                logLine("could not ask GitHub which pull requests are open: ${open.reason}")
                emptyList()
            }
        }
    }

    private fun textsOf(issues: List<ReadyIssue>): Map<String, String>? {
        val texts = mutableMapOf<String, String>()
        for (issue in issues) {
            val blockers = linear.blockersOf(issue.identifier).orElse { return logNotWritten(issue.identifier, it) }
            texts[issue.identifier] = textOf(issue, blockers)
        }
        return texts
    }

    private fun textOf(issue: ReadyIssue, blockers: List<String>): String {
        val parts =
            mapOf(
                "TITLE" to issue.title.replace(controlCharacter, " "),
                "DESCRIPTION" to issue.description.orEmpty(),
                "TICKET" to issue.identifier,
            )
        val text = mark.replace(settings[Setting.TICKET_TEMPLATE]) { parts.getValue(it.groupValues.last()) }
        return text + (if (blockers.isEmpty()) "" else "\n\nBlocked by: ${blockers.joinToString()}") + "\n"
    }

    @Suppress("CaughtExceptionLogging") // -- this logs it in dispatch.log
    private fun write(ticket: String, text: String): Boolean =
        try {
            val file = folder.resolve("$ticket.md")
            if (!file.toFile().hasText) file.replaceText(text)
            logLine("$ticket: queued, because its Linear issue is ready")
            true
        } catch (failed: IOException) {
            logNotWritten(ticket, "$failed")
            false
        }

    private fun logNotWritten(ticket: String, reason: String?): Nothing? {
        logLine("$ticket: could not write its file or ask Linear what blocks it${suffix(reason)}")
        return null
    }

    private fun logLine(message: String) = log(message.replace(controlCharacter, " "))
}
