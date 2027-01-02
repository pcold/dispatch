package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.Linear
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.command.orRefuse
import dev.pmcb.dispatch.github.GitHubReader
import dev.pmcb.dispatch.github.GitHubWriter
import dev.pmcb.dispatch.github.PullRequestState
import dev.pmcb.dispatch.http.HttpTransport
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.state.StateRecord
import dev.pmcb.dispatch.state.StateStore
import dev.pmcb.dispatch.state.TicketState
import java.io.PrintStream
import java.nio.file.Path
import kotlin.io.path.name

internal class ReviewRecords(
    runner: ProcessRunner,
    transport: HttpTransport,
    settings: Settings,
    guard: Path,
    private val errors: PrintStream,
) {
    private val ticket = guard.name
    private val failure = "refused to push until the reviews of $ticket can be read and recorded"
    private val hasKey = settings[Setting.LINEAR_API_KEY] != null
    private val reader = GitHubReader(runner, settings)
    private val store =
        StateStore(
            reader,
            GitHubWriter(runner, settings),
            Linear(transport, settings[Setting.LINEAR_API_KEY], errors::println),
            guard.parent.resolveSibling("records.lock"),
        )
    private val pulls by lazy { reader.numbersOf(ticket).orRefuse(failure) }
    private val hasPlace get() = hasKey || pulls.isNotEmpty()

    fun read(): TicketState {
        if (!hasPlace) {
            errors.println(
                "dispatch: this review is not recorded, " +
                    "because $ticket has no pull request and LINEAR_API_KEY is missing",
            )
        }
        return store.read(ticket, pulls).orRefuse(failure)
    }

    fun add(record: StateRecord) {
        if (hasPlace) store.write(ticket, pulls, listOf(record)).orRefuse(failure)
    }

    fun descriptionOf(branch: String): String {
        val pull = reader.currentOf(branch).orRefuse(failure)?.takeIf { it.state == PullRequestState.OPEN }
        return pull?.let { "${it.title}\n${reader.pullRequest(it.number).orRefuse(failure).description}\n" }.orEmpty()
    }
}
