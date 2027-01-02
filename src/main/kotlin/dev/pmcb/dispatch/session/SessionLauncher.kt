package dev.pmcb.dispatch.session

import dev.pmcb.dispatch.Linear
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.git.ifGitFails
import dev.pmcb.dispatch.newUuid
import dev.pmcb.dispatch.observed.SessionRecord
import dev.pmcb.dispatch.observed.SessionRecords
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.process.Processes
import dev.pmcb.dispatch.push.PushGuard
import dev.pmcb.dispatch.readOrNull
import dev.pmcb.dispatch.replaceText
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.time.Clock

private const val NOT_RUNNING = 0L
private val eventJson = Json { ignoreUnknownKeys = true }

internal class SessionLauncher(
    private val runner: ProcessRunner,
    private val settings: Settings,
    private val engine: Path,
    private val processes: Processes,
    private val linear: Linear,
    private val log: (String) -> Unit,
) {
    private val home = settings[Setting.DISPATCH_HOME]
    private val records = SessionRecords(settings, processes)

    fun launch(inputs: PromptInputs, previous: SessionRecord?, resumes: Int): SessionRecord {
        val ticket = inputs.ticket
        val logs = home.resolve("logs")
        val attempt =
            1 + generateSequence(1) { it + 1 }.takeWhile { logs.resolve("$ticket-$it.prompt.md").exists() }.count()
        val files = SessionFiles(logs.resolve("$ticket-$attempt"), home.resolve("state/$ticket.exit"))
        val guard = home.resolve("push-guard/$ticket")
        val begun = previous?.begunSession()
        val job = jobOf(inputs.checkout.folder, begun)
        val prepared =
            SessionRecord(
                ticket,
                pid = NOT_RUNNING,
                processStart = "",
                bootId = checkNotNull(processes.bootId()) { "this computer gives no boot id" },
                attempt = attempt,
                session = job.session,
                log = "${files.output}",
                startedAt = Clock.System.now(),
                resumes = resumes,
                isResumed = job.isResumed,
            )
        files.prompt.replaceText(sessionPrompt(inputs, settings))
        installGuard(ticket, inputs.checkout.folder)
        files.exitFile.deleteIfExists()
        guard.resolve("refused").deleteIfExists()
        records.save(prepared)
        val pid = runner.startSession(engine, files, job, environmentOf(guard))
        val running = prepared.copy(pid = pid, processStart = processes.startOf(pid).orEmpty())
        records.save(running)
        val flag = if (job.isResumed) "--resume" else "--session-id"
        val window = "auto-compact window ${job.autoCompactWindow}"
        log("$ticket: launched attempt $attempt, pid $pid, $flag ${job.session}, $window")
        if (!job.isResumed) linear.moveToInProgress(ticket)
        return running
    }

    private fun jobOf(worktree: Path, begun: String?) =
        SessionJob(
            worktree = "$worktree",
            session = begun ?: newUuid(),
            isResumed = begun != null,
            model = settings[Setting.MODEL],
            permissionMode = settings[Setting.PERMISSION_MODE],
            maxTurns = settings[Setting.MAX_TURNS],
            mode = settings[Setting.MODE],
            autoCompactWindow = settings[Setting.AUTO_COMPACT_WINDOW],
        )

    @Suppress("CaughtExceptionLogging") // -- this logs it in dispatch.log, and the job wrapper then starts no session
    private fun installGuard(ticket: String, worktree: Path) {
        fun logFailure(reason: String) = log("$ticket: could not install the push guard: $reason")
        try {
            ifGitFails(::logFailure) { PushGuard(runner, home, ticket).install(worktree) }
        } catch (failure: IOException) {
            logFailure("$failure")
        }
    }

    private fun environmentOf(guard: Path): Map<String, String> =
        mapOf(
            "DISPATCH_ENGINE" to "$engine",
            "BUILD_LOCK" to "${settings[Setting.BUILD_LOCK] ?: ""}",
            "DISPATCH_BASE_BRANCH" to settings[Setting.BASE_BRANCH],
            "DISPATCH_BRANCH_PREFIX" to settings[Setting.BRANCH_PREFIX],
            "DISPATCH_CI_CAP" to "${settings[Setting.CI_CAP]}",
            "DISPATCH_REVIEW_CAP" to "${settings[Setting.REVIEW_CAP]}",
            "DISPATCH_REVIEW_CONTRACT" to settings[Setting.REVIEW_CONTRACT],
            "DISPATCH_PERMISSION_MODE" to settings[Setting.PERMISSION_MODE],
            "DISPATCH_HIGH_RISK_PATHS" to settings[Setting.HIGH_RISK_PATHS].joinToString(" "),
            "DISPATCH_BLOCKING_LABELS" to settings[Setting.FINDING_LABELS].filter { it != "NIT" }.joinToString(","),
            "DISPATCH_LOCAL_REVIEW" to settings[Setting.LOCAL_REVIEW].orEmpty(),
            "DISPATCH_GH_REPO" to settings[Setting.GH_REPO],
            "DISPATCH_PUSH_GUARD" to "$guard",
        )
}

private fun SessionRecord.begunSession(): String? {
    val errors = File("${log.removeSuffix(".jsonl")}.stderr")
    return firstIn(File(log), ::sessionOfInit)
        ?: session.takeIf {
            isResumed &&
                firstIn(errors) { line -> line.takeIf { "No conversation found" in it } } == null
        }
}

private fun firstIn(file: File, find: (String) -> String?): String? =
    if (file.exists()) file.useLines { it.firstNotNullOfOrNull(find) } else null

private fun sessionOfInit(line: String): String? =
    readOrNull { eventJson.decodeFromString<Event>(line) }
        ?.takeIf { it.subtype == "init" }?.session?.ifEmpty { null }

@Serializable
private data class Event(
    val subtype: String = "",
    @SerialName("session_id") val session: String = "",
)
