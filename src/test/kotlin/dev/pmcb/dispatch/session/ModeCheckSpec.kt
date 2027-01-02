package dev.pmcb.dispatch.session

import dev.pmcb.dispatch.Refusal
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.process.FakeProcessRunner
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.process.SystemProcessRunner
import dev.pmcb.dispatch.sandbox
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.seconds

private const val MARKET = """"market": {"source": {"source": "github", "repo": "example-owner/market"}}"""
private val variables =
    mapOf(
        "PATH" to System.getenv("PATH"),
        "ANTHROPIC_API_KEY" to "x",
        "CLAUDE_CODE_USE_BEDROCK" to "1",
        "CLAUDE_CODE_OAUTH_TOKEN" to "x",
    )

private fun listing(commands: List<String>) =
    """{"type":"system","subtype":"init","slash_commands":${Json.encodeToString(commands)}}""" + "\n"

private fun settingsWith(plugins: String, markets: String = "") =
    """{"extraKnownMarketplaces": {$markets}, "enabledPlugins": {$plugins}}"""

private class ModeSandbox(root: Path) {
    val repository: Path = root.resolve("repo").createDirectory()
    val commands = mutableListOf("usage")
    val plugins = mutableMapOf<String, String>()
    val log = mutableListOf<String>()
    var mode: String? = null
    var answer: () -> Outcome = { Outcome(0, listing(commands)) }
    private val runner = FakeProcessRunner(mapOf("claude" to ::claude))
    val started = runner.commands
    val questions get() = started.filter { it.words[1] == "-p" }
    val installs get() = started.filter { it.words[1] == "plugin" }
    val pluginCalls get() = installs.map { it.words.drop(2).joinToString(" ") }

    fun projectSettings(text: String) =
        repository.resolve(".claude").createDirectories().resolve("settings.json").writeText(text)

    fun check() {
        val texts = mutableMapOf<Setting<*>, String>(Setting.REPO_DIR to "$repository")
        mode?.let { texts[Setting.MODE] = it }
        ModeCheck(runner, Settings(texts), variables, log::add).check()
    }

    fun refusal(): String = shouldThrow<Refusal> { check() }.message.orEmpty()

    private fun claude(words: List<String>): Outcome {
        if (words[1] == "-p") return answer()
        if (words[2] == "marketplace") return Outcome(0, "added ${words[4]}\n")
        val skill = plugins[words[3]] ?: return Outcome(1, errors = "cannot install ${words[3]}\n")
        commands += skill
        return Outcome(0, "installed ${words[3]}\n")
    }
}

private fun modeSandbox(test: ModeSandbox.() -> Unit) = sandbox { ModeSandbox(root).test() }

class ModeCheckSpec : FunSpec({
    listOf(
        null to "poteto-mode",
        null to "pstack:poteto-mode",
        "/my-mode" to "my-mode",
        "/my-plugin:my-mode" to "my-plugin:my-mode",
    ).forEach { (configured, command) ->
        test("claude has the skill of MODE ${configured ?: "by default"} as $command") {
            modeSandbox {
                mode = configured
                commands += command
                projectSettings(settingsWith(""""a@market": true""", MARKET))

                check()

                questions.size shouldBe 1
                installs.shouldBeEmpty()
            }
        }
    }

    test("claude is asked in the repository without hooks and without a model") {
        modeSandbox {
            commands += "poteto-mode"

            check()

            val question = started.single()
            question.directory shouldBe repository
            question.input shouldBe "/usage\n"
            question.words shouldBe
                listOf("claude", "-p", "--no-session-persistence", "--settings", """{"disableAllHooks":true}""") +
                listOf("--output-format", "stream-json", "--verbose")
        }
    }

    test("an empty MODE asks claude nothing") {
        modeSandbox {
            mode = ""
            check()
            started.shouldBeEmpty()
        }
    }

    test("a skill whose name only contains the name of MODE is another one") {
        modeSandbox {
            commands += listOf("poteto-mode-2", "my-poteto-mode", "poteto-mode:other", "Poteto-Mode", "/poteto-mode")

            refusal() shouldBe
                "claude has no skill for MODE /poteto-mode in $repository. Install it there or for the user, enable " +
                "its plugin in .claude/settings.json there (dispatch.log has the errors of an install), or set MODE " +
                "in the config"
        }
    }

    test("a skill without its plugin is not the one that MODE names with its plugin") {
        modeSandbox {
            mode = "/second:poteto-mode"
            commands += listOf("poteto-mode", "first:poteto-mode")
            refusal() shouldContain "claude has no skill for MODE /second:poteto-mode"
        }
    }

    test("the list of commands counts between other lines and after a failure and after the time limit") {
        val list = listing(listOf("poteto-mode"))
        listOf(
            "warning: not JSON\n\n[]\n\"text\"\n{\"subtype\":\"hook\"}\n$list{\"type\":\"result\"}\n",
            listing(emptyList()) + list,
            "$list{\"type\":\"assis",
            list.trim(),
        ).forEach { output ->
            listOf(0, 1, null).forEach { exitCode ->
                modeSandbox {
                    answer = { Outcome(exitCode, output) }
                    check()
                }
            }
        }
    }

    test("the engine stops if claude gives no list of commands") {
        listOf(
            "",
            "not JSON\n",
            listing(emptyList()),
            "{\"subtype\":\"init\"}\n",
            "{\"subtype\":\"init\",\"slash_commands\":null}\n",
            "{\"subtype\":\"init\",\"slash_commands\":\"poteto-mode\"}\n",
            "{\"subtype\":\"other\",\"slash_commands\":[\"poteto-mode\"]}\n",
            listing(listOf("poteto-mode")).dropLast(3),
        ).forEach { output ->
            modeSandbox {
                projectSettings(settingsWith(""""a@market": true""", MARKET))
                answer = { Outcome(1, output, "no answer\n") }

                refusal() shouldBe "could not ask claude in $repository for its skills, to check MODE; see dispatch.log"

                log.single() shouldContain "no answer"
                installs.shouldBeEmpty()
            }
        }
    }

    test("claude has 60 seconds for its list and 300 seconds for each plugin command") {
        modeSandbox {
            plugins["a@market"] = "a:poteto-mode"
            projectSettings(settingsWith(""""a@market": true""", MARKET))
            check()
            questions.map { it.timeout } shouldBe listOf(60.seconds, 60.seconds)
            installs.map { it.timeout } shouldBe listOf(300.seconds, 300.seconds)
        }
        modeSandbox {
            answer = { Outcome(null) }
            refusal() shouldContain "could not ask claude"
            log.single() shouldContain "1m"
        }
    }

    test("a missing skill is installed from the project settings one plugin at a time") {
        modeSandbox {
            plugins += mapOf("first@market" to "first:other", "second@market" to "second:poteto-mode")
            val pinned = """{"source": "git", "url": "https://example.com/pinned.git", "ref": "v1"}"""
            projectSettings(
                settingsWith(
                    """"disabled@market": false, "unset@market": null, "broken@pinned": true, "known@elsewhere": true,
                    "first@market": true, "second@market": ["1.0.0"], "unneeded@market": true""",
                    """$MARKET, "pinned": {"source": $pinned}""",
                ),
            )

            check()

            pluginCalls shouldBe
                listOf(
                    "marketplace add https://example.com/pinned.git#v1 --scope project",
                    "install broken@pinned --scope project",
                    "install known@elsewhere --scope project",
                    "marketplace add example-owner/market --scope project",
                    "install first@market --scope project",
                    "marketplace add example-owner/market --scope project",
                    "install second@market --scope project",
                )
            started.map { it.directory }.toSet() shouldBe setOf(repository)
            installs.map { it.input }.toSet() shouldBe setOf("")
            val text = log.joinToString("\n")
            listOf(
                "MODE /poteto-mode is missing: installing plugin broken@pinned",
                "cannot install broken@pinned",
                "not adding the marketplace of known@elsewhere",
                "installed second@market",
            ).forEach { text shouldContain it }
        }
    }

    test("a plugin command that does not end does not stop the check") {
        modeSandbox {
            val runner =
                FakeProcessRunner(
                    mapOf(
                        "claude" to { words ->
                            if (words[1] == "plugin") Outcome(null, "half\n") else Outcome(0, listing(commands))
                        },
                    ),
                )
            projectSettings(settingsWith(""""a@market": true, "b@market": true""", MARKET))
            val check = ModeCheck(runner, Settings(mapOf(Setting.REPO_DIR to "$repository")), variables, log::add)

            shouldThrow<Refusal> { check.check() }.message shouldContain "claude has no skill for MODE"

            runner.commands.count { it.words[2] == "install" } shouldBe 2
            log.count { "5m" in it } shouldBe 4
        }
    }

    test("a MODE that names its plugin installs only that one") {
        modeSandbox {
            mode = "/second:poteto-mode"
            plugins += listOf("first", "second", "secondary").associate { "$it@market" to "$it:poteto-mode" }
            projectSettings(
                settingsWith(""""first@market": true, "secondary@market": true, "second@market": true""", MARKET),
            )

            check()

            pluginCalls.filter { it.startsWith("install") } shouldBe listOf("install second@market --scope project")
        }
    }

    test("a marketplace that claude keeps as it is is added") {
        listOf(
            """{"source": "github", "repo": "example-owner/m"}""" to "example-owner/m",
            """{"source": "github", "repo": "example-owner/m", "ref": "v1"}""" to "example-owner/m#v1",
            """{"repo": "example-owner/m", "ref": "", "source": "github"}""" to "example-owner/m",
            """{"source": "github", "repo": "example-owner/m", "ref": null}""" to "example-owner/m",
            """{"source": "git", "url": "https://example.com/m.git"}""" to "https://example.com/m.git",
            """{"source": "git", "url": "https://example.com/m.git", "ref": "v1"}""" to "https://example.com/m.git#v1",
            """{"source": "directory", "path": "/example/a b"}""" to "/example/a b",
            """{"source": "file", "path": "/example/marketplace.json"}""" to "/example/marketplace.json",
        ).forEach { (source, argument) ->
            modeSandbox {
                plugins["a@m"] = "a:poteto-mode"
                projectSettings(settingsWith(""""a@m": true""", """"m": {"source": $source, "autoUpdate": true}"""))

                check()

                installs.map { it.words.drop(2) } shouldBe
                    listOf(
                        listOf("marketplace", "add", argument, "--scope", "project"),
                        listOf("install", "a@m", "--scope", "project"),
                    )
            }
        }
    }

    test("any other marketplace is not added") {
        listOf(
            """{"source": {"source": "directory", "path": "tools/market"}}""",
            """{"source": {"source": "directory", "path": "/example/m", "ref": "v1"}}""",
            """{"source": {"source": "file", "path": "marketplace.json"}}""",
            """{"source": {"source": "github", "repo": "example-owner/m", "path": "sub/marketplace.json"}}""",
            """{"source": {"source": "github", "repo": ""}}""",
            """{"source": {"source": "github", "repo": 5}}""",
            """{"source": {"source": "github", "repo": "example-owner/m", "ref": 5}}""",
            """{"source": {"source": "github"}}""",
            """{"source": {"source": "git", "url": "https://example.com/suffix"}}""",
            """{"source": {"source": "url", "url": "https://example.com/m.git"}}""",
            """{"source": {"repo": "example-owner/m"}}""",
            """{"source": "example-owner/m"}""",
            """{"source": null}""",
            "{}",
            "null",
            "\"example-owner/m\"",
        ).forEach { market ->
            modeSandbox {
                plugins["a@m"] = "a:poteto-mode"
                projectSettings(settingsWith(""""a@m": true""", """"m": $market"""))

                check()

                pluginCalls shouldBe listOf("install a@m --scope project")
                log.count { it.startsWith("not adding the marketplace of a@m") } shouldBe 1
            }
        }
    }

    test("a plugin without a marketplace in the settings is installed without adding one") {
        listOf(
            """{"enabledPlugins": {"a@m": true}}""",
            """{"extraKnownMarketplaces": null, "enabledPlugins": {"a@m": true}, "other": 1}""",
        ).forEach { settings ->
            modeSandbox {
                plugins["a@m"] = "a:poteto-mode"
                projectSettings(settings)
                check()
                pluginCalls shouldBe listOf("install a@m --scope project")
            }
        }
        modeSandbox {
            plugins["alone"] = "alone:poteto-mode"
            projectSettings(settingsWith(""""alone": true""", MARKET))
            check()
            pluginCalls shouldBe listOf("install alone --scope project")
        }
    }

    test("a missing skill that no enabled plugin has stops the engine") {
        modeSandbox {
            projectSettings(settingsWith(""""example@market": true""", MARKET))
            refusal() shouldContain "claude has no skill for MODE /poteto-mode in $repository"
            pluginCalls.last() shouldBe "install example@market --scope project"
            log.last() shouldContain "cannot install example@market"
        }
    }

    test("project settings without an enabled plugin install nothing") {
        listOf(
            settingsWith(""""a@market": false""", MARKET),
            settingsWith("", MARKET),
            """{"enabledPlugins": null}""",
            "{}",
            null,
        ).forEach { settings ->
            modeSandbox {
                settings?.let(::projectSettings)
                refusal() shouldContain "claude has no skill for MODE"
                installs.shouldBeEmpty()
                log.shouldBeEmpty()
            }
        }
    }

    test("project settings that cannot be read install nothing and the log says why") {
        listOf("", "{", "[]", "null", """{"enabledPlugins": ["a@market"]}""").forEach { settings ->
            modeSandbox {
                projectSettings(settings)
                refusal() shouldContain "claude has no skill for MODE"
                installs.shouldBeEmpty()
                log.single() shouldContain "$repository/.claude/settings.json"
            }
        }
    }

    test("no billing variable reaches the question or an install") {
        modeSandbox {
            plugins["a@market"] = "a:poteto-mode"
            projectSettings(settingsWith(""""a@market": true""", MARKET))

            check()

            questions.shouldNotBeEmpty()
            installs.shouldNotBeEmpty()
            started.forEach { command ->
                val names = SystemProcessRunner(variables).run(command.copy(words = listOf("env"))).output.lines()
                names.map { it.substringBefore('=') }.filter { it in variables }.sorted() shouldBe
                    listOf("CLAUDE_CODE_OAUTH_TOKEN", "PATH")
            }
        }
    }

    test("the settings of this repository install the plugin of the default MODE") {
        modeSandbox {
            plugins["pstack@cursor-plugins"] = "pstack:poteto-mode"
            projectSettings(Path.of(".claude/settings.json").readText())

            check()

            pluginCalls shouldBe
                listOf(
                    "marketplace add cursor/plugins --scope project",
                    "install pstack@cursor-plugins --scope project",
                )
        }
    }
})
