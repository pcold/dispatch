package dev.pmcb.dispatch

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.paths.shouldExist
import io.kotest.matchers.paths.shouldNotExist
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.isDirectory
import kotlin.io.path.moveTo
import kotlin.io.path.readText
import kotlin.io.path.writeText

class ConfigSpec : FunSpec({
    fun Sandbox.installRefuses(message: String) {
        dispatch("install") shouldBe Run(1, "dispatch: $message\n")
        home.shouldNotExist()
    }

    listOf(
        Triple("a bare value", "@/slots-1.a", "@/slots-1.a"),
        Triple("a value in single quotes", "'@/a \$HOME \\ \"b\"'", "@/a \$HOME \\ \"b\""),
        Triple("a value in double quotes", "\"@/a 'b'\"", "@/a 'b'"),
        Triple("a value with escapes", "\"@/a\\\"b\\\\c\\\$HOME\\`\"", "@/a\"b\\c\$HOME`"),
        Triple("a value with a line break", "\"@/a\\nb\"", "@/a\nb"),
        Triple("a value with variables", "\"\$HOME/\$REPO_DIR/\$DISPATCH_HOME/x\"", "@/home/@/repo/@/d/x"),
    ).forEach { (form, text, expected) ->
        test("the config accepts $form") {
            sandbox {
                config("SLOT_DIR=${text.replace("@", "$root")}", "MACHINE_MAX_JOBS=1")

                dispatch("install") shouldBe Run(0, "")

                root.resolve(expected.replace("@", "$root")).isDirectory() shouldBe true
            }
        }
    }

    listOf(
        "a b",
        "\$HOME",
        "'a'b'",
        "\"a",
        "\"a\"b\"",
        "\"\\x\"",
        "\"`id`\"",
        "\"\$(id)\"",
        "\"\$USER\"",
        "\"a\\\"",
    ).forEach { text ->
        test("the config refuses the value $text without printing it") {
            sandbox {
                config("SLOT_DIR=$text")

                installRefuses(
                    "config: .dispatch/config.sh line 6: cannot read the value of SLOT_DIR. " +
                        "See \"File format\" in the README",
                )
            }
        }
    }

    test("the config ignores comments and empty lines") {
        sandbox {
            config("# a comment", "", "  # another one", "\t")

            dispatch("install") shouldBe Run(0, "")
        }
    }

    listOf("echo hi", "=x", "slot_dir=/x", "export SLOT_DIR=/x").forEach { line ->
        test("the config refuses the line $line") {
            sandbox {
                config(line)

                installRefuses("config: .dispatch/config.sh line 6 is not KEY=value")
            }
        }
    }

    test("each file sets only its own keys") {
        sandbox {
            config("REPO_DIR=/x")
            installRefuses("config: .dispatch/config.sh line 6 cannot set REPO_DIR")

            machine("GATES=true")
            installRefuses("config: $root/machine.sh line 4 cannot set GATES")
        }
    }

    test("a machine file must exist") {
        sandbox {
            dispatchWith(listOf("$root/missing.sh", "install")) shouldBe
                Run(1, "dispatch: cannot read the machine file: $root/missing.sh\n")
        }
    }

    listOf("REPO_DIR", "DISPATCH_HOME", "WORKTREE_ROOT").forEach { key ->
        test("the machine file must set $key to an absolute path") {
            sandbox {
                machine("$key=")
                installRefuses("config: $key is required in $root/machine.sh")

                machine("$key=relative")
                installRefuses("config: $key must be an absolute path")
            }
        }
    }

    listOf("LINEAR_TEAM", "GH_REPO", "PROMPT_FILE", "GATES").forEach { key ->
        test("the project must set $key") {
            sandbox {
                config("$key=")

                installRefuses("config: $key is required")
            }
        }
    }

    test("the project must set LOCAL_REVIEW even if it is empty") {
        sandbox {
            git.publishedConfig = git.publishedConfig.replace("LOCAL_REVIEW=\n", "")

            installRefuses("config: LOCAL_REVIEW is required. Set it to \"\" to turn the local review off")
        }
    }

    listOf("PROMPT_FILE", "BUILD_LOCK", "NOTIFY_CMD", "FINDINGS_GATE", "SLOT_DIR").forEach { key ->
        test("$key must be an absolute path") {
            sandbox {
                config("$key=relative")

                installRefuses("config: $key must be an absolute path")
            }
        }
    }

    listOf("DISPATCH_HOME", "WORKTREE_ROOT").forEach { key ->
        test("the config refuses a $key that cannot be a path") {
            sandbox {
                machine("$key='/a\u0000b'")

                installRefuses("could not read the config: Nul character not allowed")
            }
        }
    }

    test("install refuses a config that it cannot read because of a file system error") {
        sandbox {
            git.startError = IOException("No space left on device")

            installRefuses("could not read the config: java.io.IOException: No space left on device")
        }
    }

    test("a machine file with a slash after its name is refused") {
        sandbox {
            dispatchWith(listOf("$machineFile/", "install")) shouldBe
                Run(1, "dispatch: cannot read the machine file: $machineFile/\n")
        }
    }

    test("REPO_DIR must be a git repository") {
        sandbox {
            machine("REPO_DIR=$root/other")

            installRefuses("config: REPO_DIR is not a git repository")
        }
    }

    test("the default branch must have a config") {
        sandbox {
            git.publishedConfig = ""

            installRefuses(
                "config: no .dispatch/config.sh on the default branch of origin in $root/repo. " +
                    "If it is there now, run install",
            )
        }
    }

    listOf<Pair<String, FakeGit.(String) -> Unit>>(
        "fetch" to { fetchError = it },
        "update of the default branch" to { headError = it },
    ).forEach { (step, breakWith) ->
        test("install goes on with the last fetched config after a failed $step") {
            sandbox {
                git.fetchedConfig = git.publishedConfig
                git.breakWith("fatal: no network\n")
                home.createDirectories()
                val warning = "could not update $root/repo, so this uses .dispatch/config.sh as of its last fetch"

                dispatch("install") shouldBe Run(0, "fatal: no network\ndispatch: $warning\n")

                home.resolve("dispatch.log").readText() shouldBe "2026-01-02T03:04:05Z install: $warning\n"
            }
        }
    }

    test("install prints the warnings of a fetch that succeeds") {
        sandbox {
            git.fetchWarning = "warning: a new host key\n"

            dispatch("install") shouldBe Run(0, "warning: a new host key\n")
        }
    }

    test("install goes on after a failed fetch if it cannot write the log") {
        sandbox {
            git.fetchedConfig = git.publishedConfig
            git.fetchError = "fatal: no network\n"
            home.resolve("dispatch.log").createDirectories()

            val run = dispatch("install")

            run.exitCode shouldBe 0
            run.errors shouldContain "dispatch: could not write dispatch.log: "
            home.resolve("queue.txt").shouldExist()
        }
    }

    test("a failed fetch before the first install writes no log") {
        sandbox {
            git.fetchedConfig = git.publishedConfig
            git.fetchError = "fatal: no network\n"

            dispatch("install").exitCode shouldBe 0

            home.resolve("dispatch.log").shouldNotExist()
        }
    }

    test("the last line of a key counts even without a line break at the end of the file") {
        sandbox {
            config("MODEL=first", "MODEL=second")
            git.publishedConfig += "MAX_JOBS=4"

            load()[Setting.MODEL] shouldBe "second"
            load()[Setting.MAX_JOBS] shouldBe 4
        }
    }

    test("quotes keep every character and a value that a variable adds is not read again") {
        sandbox {
            environment["HOME"] = "/a \$REPO_DIR \"b\" \\n"
            config("GATES='a \"\$HOME\" \$(b) `c` \\n \\\\ # d; e'")
            load()[Setting.GATES] shouldBe "a \"\$HOME\" \$(b) `c` \\n \\\\ # d; e"

            config("GATES=\"\$HOME/x \$REPO_DIR. 'q' \\\"r\\\" \\\$HOME \\\\n \\`s\\` # t\\nnext\"")
            load()[Setting.GATES] shouldBe "/a \$REPO_DIR \"b\" \\n/x $root/repo. 'q' \"r\" \$HOME \\n `s` # t\nnext"
        }
    }

    test("a config with only empty lines sets no key") {
        sandbox {
            git.publishedConfig = "\n\n"

            installRefuses("config: LINEAR_TEAM is required")
        }
    }

    test("a variable without a value is refused") {
        sandbox {
            config("GATES=\"\$HOME/x\"")

            listOf(emptyMap(), mapOf("HOME" to "")).forEach { variables ->
                environment.clear()
                environment += variables

                dispatch("install").errors shouldContain ".dispatch/config.sh line 6: cannot read the value of GATES"
            }
        }
    }

    test("a machine file uses only a key that is set above it") {
        sandbox {
            machineFile.writeText("WORKTREE_ROOT=\"\$DISPATCH_HOME/wt\"\nDISPATCH_HOME=\"$home\"\n")

            dispatch("install").errors shouldContain "line 1: cannot read the value of WORKTREE_ROOT"
        }
    }

    test("the environment does not set a key that a file must set") {
        val keys = listOf("LINEAR_TEAM", "GH_REPO", "PROMPT_FILE", "GATES", "LOCAL_REVIEW")
        (keys + listOf("REPO_DIR", "DISPATCH_HOME", "WORKTREE_ROOT")).forEach { key ->
            sandbox {
                environment[key] = "/ambient"
                val isOther = { line: String -> !line.startsWith("$key=") }
                git.publishedConfig = git.publishedConfig.lines().filter(isOther).joinToString("\n")
                machineFile.writeText(machineFile.readText().lines().filter(isOther).joinToString("\n"))

                dispatch("once").errors shouldContain "config: $key is required"
            }
        }
    }

    test("a file refuses the keys of the other file and unknown keys") {
        listOf(
            "MAX_JOBS=2",
            "LOCAL_REVIEW=review.yml",
            "GATES='make test'",
            "MAX_JOB=2",
            "LINEAR_API_KEY=private",
            "DISPATCH_WEBHOOK_URL=https://private.example",
            "DISPATCH_WEBHOOK_SECRET=private",
        ).forEach { line ->
            sandbox {
                machine(line)

                installRefuses("config: $root/machine.sh line 4 cannot set ${line.substringBefore('=')}")
            }
        }
        listOf(
            "MAX_JOB=2",
            "IFS=,",
            "PATH=/bin",
            "ENGINE=/tmp",
            "DISPATCH_HOME=/x",
            "REPO_DIR=/x",
            "HOME=/x",
            "LINEAR_API_KEY=private",
            "DISPATCH_WEBHOOK_SECRET=private",
        ).forEach { line ->
            sandbox {
                config(line)

                installRefuses("config: .dispatch/config.sh line 6 cannot set ${line.substringBefore('=')}")
            }
        }
    }

    test("a file refuses a line of bash and starts only git") {
        listOf(
            "return 0",
            "[ x = y ] || return 0",
            "touch \"\$RAN\"",
            "f() { touch \"\$RAN\"; }",
            "function f {",
            "}",
            "export WORKTREE_ROOT=/x",
            "unset WORKTREE_ROOT",
            "WORKTREE_ROOT+=/x",
            "WORKTREE_ROOT = /x",
            " WORKTREE_ROOT=/x",
            "=/x",
        ).forEach { line ->
            sandbox {
                machine(line)
                installRefuses("config: $root/machine.sh line 4 is not KEY=value")
                runner.commands.shouldBeEmpty()
            }
            sandbox {
                config(line)
                installRefuses("config: .dispatch/config.sh line 6 is not KEY=value")
                runner.commands.map { it.words.first() }.distinct() shouldBe listOf("git")
            }
        }
    }

    test("only a quoted value has letters outside ASCII") {
        sandbox {
            config("GATES='\u00e9'")
            load()[Setting.GATES] shouldBe "\u00e9"

            config("GATES=\u00e9")
            dispatch("install").errors shouldContain "line 7: cannot read the value of GATES."
        }
    }

    test("a no-break space does not make a line blank") {
        sandbox {
            config("\u00a0")

            installRefuses("config: .dispatch/config.sh line 6 is not KEY=value")
        }
    }

    test("a file refuses a value that bash would run or expand") {
        val refused =
            listOf(
                "\$(touch \"\$RAN\")",
                "\"\$(touch \"\$RAN\")\"",
                "`touch \"\$RAN\"`",
                "\"`touch \$RAN`\"",
                "/x; touch \"\$RAN\"",
                "/x # comment",
                "\"/x\" # comment",
                "\"/x\" \"y\"",
                "'/x' 'y'",
                "\"/x",
                "'/x",
                "\"",
                "'",
                "\"/x\\\"",
                "\"/x\\y\"",
                "\$HOME",
                "\"\$RAN\"",
                "\"\${HOME}\"",
                "\"\$HOMES\"",
                "\"\$\"",
                "/~x",
                "/x*",
                "/x ",
                "/x\r",
                "\"/x\"\r",
                "(/x)",
            )
        refused.forEach { value ->
            sandbox {
                machine("WORKTREE_ROOT=$value")
                dispatch("install").errors shouldContain "line 4: cannot read the value of WORKTREE_ROOT."
                runner.commands.shouldBeEmpty()
            }
            sandbox {
                config("GATES=$value")
                dispatch("install").errors shouldContain "line 6: cannot read the value of GATES."
            }
        }
    }

    listOf("install", "run", "once", "status", "cleanup", "hold", "release").forEach { command ->
        test("$command reads the config that origin has now") {
            sandbox {
                environment["LINEAR_API_KEY"] = "hidden-value"
                config("MAX_JOBS=2")
                load("install")[Setting.MAX_JOBS] shouldBe 2
                config("MAX_JOBS=3")

                load(command)[Setting.MAX_JOBS] shouldBe 3
            }
        }
    }

    test("a command refuses a config that was deleted on origin") {
        sandbox {
            load("install")
            git.publishedConfig = ""

            dispatch("status").errors shouldContain "config: no .dispatch/config.sh on the default branch of origin"
        }
    }

    test("the config comes from the default branch of a real origin") {
        sandbox {
            val origin = TestRepository(root.resolve("origin"))

            fun publish(line: String) {
                origin.write(".dispatch/config.sh", "${git.publishedConfig}$line\n")
                origin.commit()
            }
            publish("MAX_JOBS=2")
            origin.git("clone", "-q", "${origin.folder}", "$root/repo")
            root.resolve("repo/.dispatch/config.sh").writeText("MAX_JOBS=7\n")
            load("once", origin.runner)[Setting.MAX_JOBS] shouldBe 2

            origin.git("branch", "-q", "trunk")
            publish("MAX_JOBS=3")
            load("once", origin.runner)[Setting.MAX_JOBS] shouldBe 3

            origin.git("checkout", "-q", "trunk")
            load("once", origin.runner)[Setting.MAX_JOBS] shouldBe 2

            origin.folder.moveTo(root.resolve("away"))
            load("once", origin.runner)[Setting.MAX_JOBS] shouldBe 2
        }
    }

    test("the engine accepts the configs of this repository") {
        val commentedKey = Regex("^#([A-Z_]+=)", RegexOption.MULTILINE)
        listOf(".dispatch/config.sh", "example/config.sh").forEach { file ->
            sandbox {
                git.publishedConfig = Path.of(file).readText().replace(commentedKey, "$1")
                machineFile.writeText(Path.of("example/machine.sh").readText())
                git.repository = "$root/home/code/example-repo"

                dispatch("install") shouldBe Run(0, "")

                root.resolve("home/example-dispatch/state").isDirectory() shouldBe true
            }
        }
    }
})
