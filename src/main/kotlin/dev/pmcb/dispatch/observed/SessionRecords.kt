package dev.pmcb.dispatch.observed

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.process.Processes
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID
import kotlin.io.path.createParentDirectories
import kotlin.time.Instant

private val recordJson = Json { ignoreUnknownKeys = true }

@Serializable
internal data class SessionRecord(
    val ticket: String,
    val pid: Long,
    val processStart: String,
    val bootId: String,
    val attempt: Int,
    val session: String,
    val log: String,
    val startedAt: Instant,
    val resumes: Int = 0,
    val timers: StopTimers = StopTimers(),
    val stopReason: String? = null,
    val isDecided: Boolean = false,
)

internal data class ObservedSession(val record: SessionRecord, val isRunning: Boolean) {
    val isOver: Boolean get() = !isRunning && record.isDecided
}

internal data class Sessions(val own: Map<String, Answer<ObservedSession>>, val others: List<Answer<ObservedSession>>) {
    val ownSlots: Int get() = own.values.count { it !is Answer.Known || !it.value.isOver }
    val machineSlots: Int get() = ownSlots + others.count { it !is Answer.Known || it.value.isRunning }
}

internal class SessionRecords(settings: Settings, private val processes: Processes) {
    private val own = settings[Setting.DISPATCH_HOME].resolve("sessions")
    private val engine = UUID.nameUUIDFromBytes("$own".toByteArray())
    private val link = settings[Setting.SLOT_DIR]?.resolve("sessions/$engine")

    fun save(record: SessionRecord) {
        if (link != null && !Files.isSymbolicLink(link)) {
            Files.createSymbolicLink(link.createParentDirectories(), own)
        }
        val draft = own.resolve("${record.ticket}.json.new").createParentDirectories()
        draft.toFile().outputStream().use { file ->
            file.write(recordJson.encodeToString(record).toByteArray())
            file.fd.sync()
        }
        Files.move(draft, own.resolve("${record.ticket}.json"), ATOMIC_MOVE)
    }

    fun read(): Answer<Sessions> =
        answerFrom("the session records") {
            val boot = requireNotNull(processes.bootId()) { "this computer gives no boot id" }
            val linked = link?.parent?.toFile()?.entries().orEmpty().map { it.canonicalFile }.toSet()
            val others = (linked - own.toFile().canonicalFile).filter { it.isDirectory }
            Sessions(sessionsIn(own.toFile(), boot), others.flatMap { sessionsIn(it, boot).values })
        }

    private fun sessionsIn(folder: File, boot: String): Map<String, Answer<ObservedSession>> =
        folder.entries().filter { it.extension == "json" }.associate { file ->
            file.nameWithoutExtension to answerFrom("$file") { sessionIn(file, boot) }
        }

    private fun sessionIn(file: File, boot: String): ObservedSession {
        val record = recordJson.decodeFromString<SessionRecord>(file.readText())
        require(record.ticket == file.nameWithoutExtension) { "it is a record of another ticket" }
        val isRunning = record.bootId == boot && processes.startOf(record.pid) == record.processStart
        return ObservedSession(record, isRunning = isRunning)
    }
}

@Suppress("CaughtExceptionLogging") // -- the caller logs the reason
internal inline fun <T> answerFrom(source: String, read: () -> T): Answer<T> =
    try {
        Answer.Known(read())
    } catch (failed: IOException) {
        Answer.Missing("cannot read $source: $failed")
    } catch (damaged: IllegalArgumentException) {
        Answer.Missing("cannot read $source: ${damaged.message?.substringBefore('\n')}")
    }

private fun File.entries(): List<File> =
    if (exists()) listFiles()?.toList() ?: throw IOException("cannot list $this") else emptyList()
