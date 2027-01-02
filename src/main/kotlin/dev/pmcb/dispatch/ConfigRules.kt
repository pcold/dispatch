package dev.pmcb.dispatch

import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isExecutable
import kotlin.io.path.isReadable

private val required = listOf(Setting.LINEAR_TEAM, Setting.GH_REPO, Setting.PROMPT_FILE, Setting.GATES)

internal val Settings.slotLimit: Long?
    get() = this[Setting.SLOT_DIR]?.let { this[Setting.MACHINE_MAX_JOBS] }

internal fun isPathThat(text: String, accepts: (Path) -> Boolean): Boolean =
    Path.of(text).let { accepts(it) && (!text.endsWith("/") || it.isDirectory()) }

internal fun validate(settings: Settings, command: String) {
    required.find { settings.textOf(it).isEmpty() }?.let { refuse("config: ${it.name} is required") }
    if (Setting.LOCAL_REVIEW !in settings) {
        refuse("config: LOCAL_REVIEW is required. Set it to \"\" to turn the local review off")
    }
    projectSettings.forEach { if (it == Setting.MACHINE_MAX_JOBS) settings.slotLimit else settings.validate(it) }
    val gate = settings.textOf(Setting.FINDINGS_GATE)
    if (gate.isNotEmpty() && !isPathThat(gate, Path::isExecutable)) refuse("config: FINDINGS_GATE is not executable")
    val promptFile = settings.textOf(Setting.PROMPT_FILE)
    if (command != "install" && !isPathThat(promptFile, Path::isReadable)) {
        refuse("config: cannot read PROMPT_FILE $promptFile")
    }
    val pulls = command in setOf("run", "once") && settings[Setting.PULL_LABEL] != null
    if (pulls && settings[Setting.LINEAR_API_KEY] == null) {
        refuse("PULL_LABEL needs LINEAR_API_KEY in the environment")
    }
    if (command == "cleanup" && settings[Setting.LINEAR_API_KEY] == null) {
        refuse("cleanup needs LINEAR_API_KEY in the environment")
    }
}
