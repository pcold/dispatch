package dev.pmcb.dispatch.github

import dev.pmcb.dispatch.OwnComment
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.ProcessRunner

internal class GitHubWriter(private val runner: ProcessRunner, private val settings: Settings) {
    fun comment(pullRequest: Int, body: String): Answer<Unit> =
        send("POST", "issues/$pullRequest/comments", "body" to body)

    fun edit(comment: OwnComment, body: String): Answer<Unit> =
        send("PATCH", "issues/comments/${comment.url.substringAfterLast("#issuecomment-")}", "body" to body)

    fun setOwnStatus(commit: String, isFailure: Boolean, description: String): Answer<Unit> {
        val state = if (isFailure) "failure" else "success"
        return send("POST", "statuses/$commit", "context" to OWN_STATUS, "state" to state, "description" to description)
    }

    private fun send(method: String, path: String, vararg fields: Pair<String, String>): Answer<Unit> {
        val words = listOf("gh", "api", "repos/${settings[Setting.GH_REPO]}/$path", "--silent", "-X", method)
        val outcome = runner.run(Command(words + fields.flatMap { (name, value) -> listOf("-f", "$name=$value") }))
        return if (outcome.succeeded) Answer.Known(Unit) else Answer.Missing(outcome.refusal)
    }
}
