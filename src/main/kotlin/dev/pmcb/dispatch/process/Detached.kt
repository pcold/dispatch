package dev.pmcb.dispatch.process

import java.io.IOException
import java.nio.file.Path

private const val START =
    """: >> "${'$'}0" || exit 1; set -m; nohup "${'$'}@" < /dev/null >> "${'$'}0" 2>&1 & echo "${'$'}!""""

internal fun ProcessRunner.startDetached(words: List<String>, environment: Map<String, String>, log: Path): Long {
    val outcome = run(Command(listOf("bash", "-c", START, "$log") + words, environment))
    return outcome.output.trim().toLongOrNull()
        ?: throw IOException("cannot start a detached process: ${outcome.errors.trim()}")
}
