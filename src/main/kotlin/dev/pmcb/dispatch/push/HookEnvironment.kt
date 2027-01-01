package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.refuse
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE

private val required = listOf(Setting.BASE_BRANCH, Setting.GH_REPO)
private val optional = listOf(Setting.CI_CAP, Setting.REVIEW_CAP, Setting.LOCAL_REVIEW)

internal class HookEnvironment(val variables: Map<String, String>, val directory: Path) {
    val settings =
        Settings(
            required.associateWith { valueOf("DISPATCH_${it.name}") } +
                optional.associateWith { variables["DISPATCH_${it.name}"].orEmpty() },
        ).apply { (required + optional).forEach(::validate) }
    val guard: Path = Path.of(valueOf("DISPATCH_PUSH_GUARD"))
    val reviews: Path = Path.of(valueOf("DISPATCH_REVIEWS"))
    val engine: Path = Path.of(valueOf("DISPATCH_ENGINE"))

    private fun valueOf(name: String): String =
        variables[name].orEmpty().ifEmpty { refuse("refused to push, because $name is not set") }
}

internal fun <T> locked(file: Path, action: (FileChannel) -> T): T =
    FileChannel.open(file, CREATE, READ, WRITE).use { channel ->
        channel.lock()
        action(channel)
    }
