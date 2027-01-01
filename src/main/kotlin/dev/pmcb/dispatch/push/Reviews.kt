package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.Linear
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.GitHubReader
import dev.pmcb.dispatch.github.GitHubWriter
import dev.pmcb.dispatch.github.flatMap
import dev.pmcb.dispatch.http.HttpTransport
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.refuse
import dev.pmcb.dispatch.state.StateStore
import dev.pmcb.dispatch.state.TicketState
import java.io.PrintStream
import java.nio.file.Path
import kotlin.io.path.name
import kotlin.io.path.writeText

private const val STOP = "End with DISPATCH_RESULT: parked review-cap"

internal class Reviews(
    runner: ProcessRunner,
    transport: HttpTransport,
    settings: Settings,
    private val guard: Path,
    private val remote: String,
    private val errors: PrintStream,
) {
    private val cap = settings[Setting.REVIEW_CAP]
    private val reader = GitHubReader(runner, settings)
    private val store =
        StateStore(
            reader,
            GitHubWriter(runner, settings),
            Linear(transport, settings[Setting.LINEAR_API_KEY], errors::println),
            guard.parent.resolveSibling("records.lock"),
        )

    fun update(): TicketState {
        val ticket = guard.name
        val answer =
            reader.unmergedPullRequestsOf(ticket).flatMap { pulls ->
                store.recordReviews(ticket, pulls.map { it.number })
            }
        val state =
            when (answer) {
                is Answer.Known -> answer.value
                is Answer.Missing -> {
                    errors.println(answer.reason)
                    refuse("refused to push to $remote: could not read or record the reviews of $ticket. Push again.")
                }
            }
        state.damaged.firstOrNull()?.let {
            refuse("refused to push, because the record of the reviews is damaged: $it. $STOP")
        }
        return state
    }

    fun requireRoom(state: TicketState) {
        if (state.reviewCount < cap) return
        val found = if (state.history.last().defects > 0) ", and the last one found a DEFECT" else ""
        val why = "all $cap reviews are used (REVIEW_CAP)$found"
        guard.resolve("refused").writeText("$why\n")
        refuse("refused to push, because $why. $STOP")
    }
}
