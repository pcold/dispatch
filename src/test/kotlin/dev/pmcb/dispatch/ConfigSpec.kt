package dev.pmcb.dispatch

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.paths.shouldExist
import io.kotest.matchers.paths.shouldNotExist
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.IOException
import kotlin.io.path.createDirectories
import kotlin.io.path.isDirectory
import kotlin.io.path.readText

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
                config("SLOT_DIR=${text.replace("@", "$root")}")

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

    listOf("PROMPT_FILE", "SLOT_DIR", "RULES_DIR").forEach { key ->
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
})
