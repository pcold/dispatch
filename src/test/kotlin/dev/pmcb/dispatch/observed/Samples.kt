package dev.pmcb.dispatch.observed

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.process.Processes
import java.nio.file.Path
import kotlin.io.path.createParentDirectories
import kotlin.io.path.writeText
import kotlin.time.Instant

internal const val LIVING = 42L
internal val now = Instant.parse("2026-01-02T03:04:05Z")

internal fun record(ticket: String = "ABC-1", pid: Long = LIVING, start: String = "900", boot: String = "boot-2") =
    SessionRecord(ticket, pid, start, boot, attempt = 2, session = "s-1", log = "/logs/$ticket.log", startedAt = now)

internal fun processesIn(folder: Path): Processes {
    fun write(file: String, text: String) = folder.resolve(file).createParentDirectories().writeText(text)
    write("sys/kernel/random/boot_id", "boot-2\n")
    write("$LIVING/stat", "$LIVING (claude) S ${List(18) { 0 }.joinToString(" ")} 900 0\n")
    return Processes(folder.toFile())
}

internal class SessionFolders(val root: Path) {
    val slots: Path = root.resolve("slots")
    private val processes = processesIn(root.resolve("proc"))

    fun job(pid: Long, session: String, base: String = "$root/d/logs/ABC-1-2") {
        val words = listOf("java", "-cp", "a.jar", "Main", "--session", base, "x.exit", """{"session":"$session"}""")
        root.resolve("proc/$pid/cmdline").writeText(words.joinToString("") { "$it\u0000" })
    }

    fun engine(home: String = "d", slots: Path? = this.slots): SessionRecords {
        val settings =
            mapOf<Setting<*>, String>(
                Setting.DISPATCH_HOME to "$root/$home",
                Setting.SLOT_DIR to "${slots ?: ""}",
            )
        return SessionRecords(Settings(settings), processes)
    }
}
