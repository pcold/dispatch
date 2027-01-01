package dev.pmcb.dispatch.command

import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.exists

internal fun scheduleName(machineFile: Path): String =
    "dispatch-${UUID.nameUUIDFromBytes("${machineFile.toRealPath()}".toByteArray())}"

internal fun isScheduled(machineFile: Path, userHome: Path): Boolean {
    val name = scheduleName(machineFile)
    return listOf("Library/LaunchAgents/$name.plist", ".config/systemd/user/$name.timer")
        .any { userHome.resolve(it).exists() }
}
