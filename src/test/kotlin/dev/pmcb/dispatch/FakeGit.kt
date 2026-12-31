package dev.pmcb.dispatch

import dev.pmcb.dispatch.process.Outcome
import java.io.IOException

class FakeGit(private val repository: String) {
    var publishedConfig = ""
    var fetchedConfig: String? = null
    var fetchWarning = ""
    var fetchError: String? = null
    var headError: String? = null
    var startError: IOException? = null

    fun run(words: List<String>): Outcome {
        startError?.let { throw it }
        if (words.take(3) !=
            listOf("git", "-C", repository)
        ) {
            return Outcome(128, errors = "fatal: not a git repository\n")
        }
        return when (words.drop(3).joinToString(" ")) {
            "rev-parse --git-dir" -> Outcome(0, ".git\n")
            "fetch -q origin" -> fetch()
            "remote set-head origin --auto" ->
                headError?.let { Outcome(1, errors = it) }
                    ?: Outcome(0, "origin/HEAD set to main\n")
            "cat-file blob refs/remotes/origin/HEAD:.dispatch/config.sh" ->
                fetchedConfig?.let { Outcome(0, it) } ?: Outcome(128, errors = "fatal: not a valid object name\n")
            else -> error("unexpected command: $words")
        }
    }

    private fun fetch(): Outcome {
        fetchError?.let { return Outcome(128, errors = it) }
        fetchedConfig = publishedConfig.ifEmpty { null }
        return Outcome(0, errors = fetchWarning)
    }
}
