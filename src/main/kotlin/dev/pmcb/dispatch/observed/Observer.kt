package dev.pmcb.dispatch.observed

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.git.Observation
import dev.pmcb.dispatch.git.TemporaryFailure
import dev.pmcb.dispatch.git.Ticket
import dev.pmcb.dispatch.git.TicketCheckout
import dev.pmcb.dispatch.git.WorktreeReader
import dev.pmcb.dispatch.git.branchName
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.Answer.Known
import dev.pmcb.dispatch.github.GitHubReader
import dev.pmcb.dispatch.github.flatMap
import dev.pmcb.dispatch.github.ifPresent
import dev.pmcb.dispatch.github.map
import dev.pmcb.dispatch.process.ProcessRunner
import kotlin.time.Instant

internal class Observer(
    private val runner: ProcessRunner,
    private val settings: Settings,
    private val records: SessionRecords,
    private val issueOf: (String) -> Answer<LinearIssue>,
    private val recordedOf: (String, ObservedPullRequest?) -> Answer<RecordedState>,
) {
    fun observe(tickets: List<String>, at: Instant): Observed {
        val sessions = records.read()
        val texts = tickets.associateWith(::textOf)
        val known = texts.map { (id, text) -> Ticket(id, (text as? Known)?.value?.raw) }
        val seen = WorktreeReader(runner, settings).read(known)
        val gitHub = GitHubReader(runner, settings)
        val observed =
            texts.mapValues { (id, text) ->
                val checkout = seen.checkoutOf(id)
                val pull = checkout.flatMap { pullOf(id, text, it.branch, gitHub) }
                ObservedTicket(
                    text = text,
                    issue = issueOf(id),
                    pull = pull,
                    checkout = checkout,
                    recorded = pull.flatMap { recordedOf(id, it) },
                    session = sessions.flatMap { it.own[id] ?: Known(null) },
                )
            }
        return Observed(at, observed, sessions)
    }

    private fun textOf(ticket: String): Answer<TicketText?> {
        val file = settings[Setting.DISPATCH_HOME].resolve("tickets/$ticket.md").toFile()
        if (!file.exists()) return Known(null)
        return answerFrom("$file") {
            file.readText().let { TicketText(it, blockersOf(it, settings[Setting.LINEAR_TEAM])) }
        }
    }

    private fun pullOf(
        ticket: String,
        text: Answer<TicketText?>,
        branch: String?,
        gitHub: GitHubReader,
    ): Answer<ObservedPullRequest?> {
        val prefix = settings[Setting.BRANCH_PREFIX]
        val head = branch?.let(::Known) ?: text.ifPresent { Known(branchName(prefix, ticket, it.raw)) }
        return head.ifPresent(gitHub::currentOf).ifPresent { listed ->
            gitHub.pullRequest(listed.number).flatMap { content ->
                gitHub.numbersOf(listed.branch).map { ObservedPullRequest(listed.number, content, it) }
            }
        }
    }
}

private fun Observation.checkoutOf(ticket: String): Answer<TicketCheckout> =
    when (this) {
        is Observation.Seen -> Known(checkouts.getValue(ticket))
        is TemporaryFailure -> Answer.Missing(message)
    }
