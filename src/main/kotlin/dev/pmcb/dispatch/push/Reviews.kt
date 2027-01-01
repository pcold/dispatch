package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.Findings
import dev.pmcb.dispatch.github.GitHubReader
import dev.pmcb.dispatch.github.PullRequest
import dev.pmcb.dispatch.github.PullRequestState
import dev.pmcb.dispatch.github.defectsOf
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.refuse
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import java.io.PrintStream
import java.nio.ByteBuffer
import java.time.Clock
import kotlin.io.path.exists
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.readLines
import kotlin.io.path.writeText

private const val DEFECT = "DEFECT"
private const val STOP = "End with DISPATCH_RESULT: parked review-cap"
private val json = Json { ignoreUnknownKeys = true }

@Serializable
internal data class LocalResult(
    val head: String,
    val verdict: String,
    val defects: Int,
    val findings: List<LocalFinding>,
    val old: Boolean = false,
)

@Serializable
internal data class LocalFinding(
    val severity: String,
    val body: String,
    private val path: String? = null,
    private val line: Int? = null,
) {
    val place: String get() = listOfNotNull(path, line).joinToString(":").ifEmpty { "pull request" }
}

internal data class OpenPullRequest(val title: String, val content: PullRequest)

internal class Reviews(
    runner: ProcessRunner,
    private val environment: HookEnvironment,
    private val clock: Clock,
    private val errors: PrintStream,
) {
    private val gitHub = GitHubReader(runner, environment.settings)
    private val file = environment.reviews
    private val counted: List<LocalResult> get() = recorded().filterNot { it.old }.distinctBy { it.head }

    fun resultOf(commit: String): LocalResult? = recorded().lastOrNull { it.head == commit }

    fun pullRequest(branch: String): OpenPullRequest? {
        val listed = known(branch, gitHub.currentOf(branch))?.takeIf { it.state == PullRequestState.OPEN }
        return listed?.let { OpenPullRequest(it.title, known(branch, gitHub.pullRequest(it.number))) }
    }

    fun requireRoom(branch: String) {
        val cap = environment.settings[Setting.REVIEW_CAP]
        val local = counted
        val ofCi = pullRequest(branch)?.let { Findings(it.content, emptyList(), defersNits = false).reviews } ?: 0
        if (local.size + ofCi < cap) return
        val found = if ((local.lastOrNull()?.defects ?: 0) > 0) ", and the last one found a DEFECT" else ""
        val why = "all $cap reviews are used (REVIEW_CAP)$found"
        environment.guard.resolve("refused").writeText("$why\n")
        refuse("refused to push, because $why. $STOP")
    }

    fun earlierDefects(branch: String): List<String> =
        counted.flatMap { it.findings }.filter { it.severity == DEFECT }.map { "${it.place}: ${it.body}" } +
            pullRequest(branch)?.let { defectsOf(it.content) }.orEmpty()

    fun recordStart() = locked(file) { }

    fun record(commit: String, output: String): LocalResult {
        val ticket = JsonPrimitive(file.nameWithoutExtension)
        val time = JsonPrimitive(clock.instant().epochSecond)
        val about = mapOf("ticket" to ticket, "time" to time, "head" to JsonPrimitive(commit))
        val record = JsonObject(about + json.parseToJsonElement(output).jsonObject)
        val result = json.decodeFromJsonElement<LocalResult>(record)
        locked(file) { it.position(it.size()).write(ByteBuffer.wrap("$record\n".toByteArray())) }
        return result
    }

    @Suppress("CaughtExceptionLogging", "SwallowedException") // -- the refusal names the cause
    private fun recorded(): List<LocalResult> =
        try {
            if (file.exists()) file.readLines().map { json.decodeFromString(it) } else emptyList()
        } catch (damage: IllegalArgumentException) {
            refuse("refused to push, because the record of the reviews is damaged: $file. $STOP")
        }

    private fun <T> known(branch: String, answer: Answer<T>): T =
        when (answer) {
            is Answer.Known -> answer.value
            is Answer.Missing -> {
                errors.println(answer.reason)
                refuse("refused to push $branch: could not read the reviews of its pull request. Push again.")
            }
        }
}
