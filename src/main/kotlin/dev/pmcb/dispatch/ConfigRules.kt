package dev.pmcb.dispatch

import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isExecutable
import kotlin.io.path.isReadable

private val required = listOf(Setting.LINEAR_TEAM, Setting.GH_REPO, Setting.PROMPT_FILE, Setting.GATES)
private val webhook = listOf(Setting.DISPATCH_WEBHOOK_URL, Setting.DISPATCH_WEBHOOK_SECRET)

internal fun isPathThat(text: String, accepts: (Path) -> Boolean): Boolean =
    Path.of(text).let { accepts(it) && (!text.endsWith("/") || it.isDirectory()) }

internal fun check(settings: Settings, command: String) {
    required.find { settings.textOf(it).isEmpty() }?.let { refuse("config: ${it.name} is required") }
    if (Setting.LOCAL_REVIEW !in settings) {
        refuse("config: LOCAL_REVIEW is required. Set it to \"\" to turn the local review off")
    }
    val hasSlots = settings.textOf(Setting.SLOT_DIR).isNotEmpty()
    projectSettings.filter { it != Setting.MACHINE_MAX_JOBS || hasSlots }.forEach(settings::validate)
    val gate = settings.textOf(Setting.FINDINGS_GATE)
    if (gate.isNotEmpty() && !isPathThat(gate, Path::isExecutable)) refuse("config: FINDINGS_GATE is not executable")
    val promptFile = settings.textOf(Setting.PROMPT_FILE)
    if (command != "install" && !isPathThat(promptFile, Path::isReadable)) {
        refuse("config: cannot read PROMPT_FILE $promptFile")
    }
    if (command in setOf("run", "once")) checkSecrets(settings)
}

private fun checkSecrets(settings: Settings) {
    if (webhook.any { settings.textOf(it).isNotEmpty() }) webhook.forEach(settings::validateAsRequired)
    if (settings[Setting.PULL_LABEL] != null && settings[Setting.LINEAR_API_KEY] == null) {
        refuse("PULL_LABEL needs LINEAR_API_KEY in the environment")
    }
}
