package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.Linear
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.GitHubReader
import dev.pmcb.dispatch.github.GitHubWriter
import dev.pmcb.dispatch.http.HttpTransport
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.refuse
import dev.pmcb.dispatch.state.ReviewHistory
import dev.pmcb.dispatch.state.StateStore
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
    private val store =
        StateStore(
            GitHubReader(runner, settings),
            GitHubWriter(runner, settings),
            Linear(transport, settings[Setting.LINEAR_API_KEY], errors::println),
            guard.parent.resolveSibling("records.lock"),
        )

    fun update(): ReviewHistory {
        val ticket = guard.name
        val history =
            when (val answer = store.reviewsOf(ticket, isRecording = true)) {
                is Answer.Known -> answer.value
                is Answer.Missing -> {
                    errors.println(answer.reason)
                    refuse("refused to push to $remote: could not read or record the reviews of $ticket. Push again.")
                }
            }
        history.damage?.let { refuse("refused to push, because $it. $STOP") }
        return history
    }

    fun requireRoom(history: ReviewHistory) {
        if (history.count < cap) return
        val why = "all $cap reviews are used (REVIEW_CAP)${history.lastDefect}"
        guard.resolve("refused").writeText("$why\n")
        refuse("refused to push, because $why. $STOP")
    }
}
