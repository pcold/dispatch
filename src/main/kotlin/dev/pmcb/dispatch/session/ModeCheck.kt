package dev.pmcb.dispatch.session

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.process.isBillingVariable
import dev.pmcb.dispatch.readOrNull
import dev.pmcb.dispatch.refuse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import java.io.IOException
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val answerLimit = 60.seconds
private val pluginLimit = 300.seconds
private val disabled = setOf(JsonNull, JsonPrimitive(value = false))
private val question =
    listOf("-p", "--no-session-persistence", "--settings", """{"disableAllHooks":true}""") +
        listOf("--output-format", "stream-json", "--verbose")
private val json = Json { ignoreUnknownKeys = true }
private val sourceJson = Json { classDiscriminator = "source" }

@Serializable
private data class SessionEvent(
    val subtype: String? = null,
    @SerialName("slash_commands") val commands: List<String>? = null,
)

@Serializable
private data class ProjectSettings(
    @SerialName("extraKnownMarketplaces") val marketplaces: JsonObject? = null,
    val enabledPlugins: JsonObject? = null,
)

@Serializable
private sealed interface MarketplaceSource {
    val argument: String?

    @Serializable
    @SerialName("github")
    data class GitHub(val repo: String, val ref: String? = null) : MarketplaceSource {
        override val argument get() = if (repo.isEmpty()) null else repo + suffixOf(ref)
    }

    @Serializable
    @SerialName("git")
    data class Git(val url: String, val ref: String? = null) : MarketplaceSource {
        override val argument get() = if (url.endsWith(".git")) url + suffixOf(ref) else null
    }

    @Serializable
    @SerialName("directory")
    data class Directory(val path: String) : MarketplaceSource {
        override val argument get() = path.takeIf { it.startsWith("/") }
    }

    @Serializable
    @SerialName("file")
    data class File(val path: String) : MarketplaceSource {
        override val argument get() = path.takeIf { it.startsWith("/") }
    }
}

private data class Plugin(val id: String, val marketplace: String?)

internal class ModeCheck(
    private val runner: ProcessRunner,
    private val settings: Settings,
    private val variables: Map<String, String>,
    private val log: (String) -> Unit,
) {
    private val repository = settings[Setting.REPO_DIR]

    fun check() {
        val mode = settings[Setting.MODE] ?: return
        val skill = mode.removePrefix("/")
        if (hasSkill(skill)) return
        val installed =
            pluginsFor(skill).any { plugin ->
                log("MODE $mode is missing: installing plugin ${plugin.id}")
                install(plugin)
                hasSkill(skill)
            }
        if (installed) return
        refuse(
            "claude has no skill for MODE $mode in $repository. Install it there or for the user, enable its plugin " +
                "in .claude/settings.json there (dispatch.log has the errors of an install), or set MODE in the config",
        )
    }

    private fun hasSkill(skill: String): Boolean {
        val outcome = claude(answerLimit, question, "/usage\n")
        if (outcome.errors.isNotBlank()) log("claude: ${outcome.errors.trim()}")
        val events =
            outcome.output.lines().mapNotNull { line ->
                readOrNull { json.decodeFromString<SessionEvent>(line) }
            }
        val commands = events.filter { it.subtype == "init" }.flatMap { it.commands.orEmpty() }
        if (commands.isEmpty()) {
            refuse("could not ask claude in $repository for its skills, to check MODE; see dispatch.log")
        }
        return commands.any { it == skill || it.endsWith(":$skill") }
    }

    private fun install(plugin: Plugin) {
        if (plugin.marketplace != null) {
            runPlugin("marketplace", "add", plugin.marketplace)
        } else {
            log(
                "not adding the marketplace of ${plugin.id}: " +
                    "the settings have no source for it that the engine can add",
            )
        }
        runPlugin("install", plugin.id)
    }

    private fun runPlugin(vararg words: String) {
        val outcome = claude(pluginLimit, listOf("plugin") + words + listOf("--scope", "project"))
        val text = (outcome.output + outcome.errors).trim()
        if (text.isNotEmpty()) log("claude plugin ${words.joinToString(" ")}: $text")
    }

    private fun claude(limit: Duration, words: List<String>, input: String = ""): Outcome {
        val billing = variables.keys.filter(::isBillingVariable).toSet()
        val command =
            Command(
                listOf("claude") + words,
                directory = repository,
                input = input,
                timeout = limit,
                removed = billing,
            )
        val outcome = runner.run(command)
        if (outcome.exitCode == null) log("stopped claude ${words.firstOrNull()}, because it took longer than $limit")
        return outcome
    }

    private fun pluginsFor(skill: String): List<Plugin> {
        val project = projectSettings()
        return project.enabledPlugins.orEmpty().filterValues { it !in disabled }.keys
            .filter { ':' !in skill || skill.startsWith("${it.substringBefore('@')}:") }
            .map { id ->
                val marketplace = id.split('@').getOrNull(1)?.let { project.marketplaces?.get(it) }
                Plugin(id, marketplace?.let(::argumentOf))
            }
    }

    @Suppress("CaughtExceptionLogging") // -- the log of the engine gets the reason, and the skill is still missing
    private fun projectSettings(): ProjectSettings {
        val file = repository.resolve(".claude/settings.json")
        if (!file.isRegularFile()) return ProjectSettings()
        val reason =
            try {
                return json.decodeFromString(file.readText())
            } catch (error: IOException) {
                "$error"
            } catch (error: IllegalArgumentException) {
                "${error.message?.substringBefore('\n')}"
            }
        log("could not read $file: $reason")
        return ProjectSettings()
    }
}

private fun suffixOf(ref: String?): String = if (ref.isNullOrEmpty()) "" else "#$ref"

private fun argumentOf(marketplace: JsonElement): String? {
    val source = (marketplace as? JsonObject)?.get("source") ?: return null
    return readOrNull { sourceJson.decodeFromJsonElement<MarketplaceSource>(source) }?.argument
}
