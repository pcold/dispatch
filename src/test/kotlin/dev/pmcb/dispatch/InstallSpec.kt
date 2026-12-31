package dev.pmcb.dispatch

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.paths.shouldNotExist
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import kotlin.io.path.isDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText

class InstallSpec : FunSpec({
    fun Sandbox.installElsewhere(): Run {
        machine("DISPATCH_HOME='$root/new'", "WORKTREE_ROOT='$root/new/worktrees'")
        config("SLOT_DIR='$root/slots'", "MACHINE_MAX_JOBS=2", "PROMPT_FILE=\"\$DISPATCH_HOME/prompt.md\"")
        return dispatch("install")
    }

    test("install creates only the folders and the queue") {
        sandbox {
            installElsewhere() shouldBe Run(0, "")

            treeOf(root.resolve("new")) shouldBe
                listOf("events", "logs", "queue.txt", "rules", "state", "tickets", "worktrees")
            root.resolve("new/queue.txt").readText() shouldBe ""
        }
    }

    test("install starts only the git commands that read the config") {
        sandbox {
            installElsewhere()

            runner.commands.map { it.words.joinToString(" ") }.shouldContainExactly(
                "git -C $root/repo rev-parse --git-dir",
                "git -C $root/repo fetch -q origin",
                "git -C $root/repo remote set-head origin --auto",
                "git -C $root/repo cat-file blob refs/remotes/origin/HEAD:.dispatch/config.sh",
            )
        }
    }

    test("install creates the slot folder") {
        sandbox {
            installElsewhere()

            root.resolve("slots").isDirectory() shouldBe true
        }
    }

    test("install creates the shared folder of the rules instead of its own") {
        sandbox {
            config("RULES_DIR='$root/shared rules'")

            dispatch("install") shouldBe Run(0, "")

            root.resolve("shared rules").isDirectory() shouldBe true
            home.resolve("rules").shouldNotExist()
        }
    }

    test("an empty RULES_DIR is the folder in the home") {
        sandbox {
            config("RULES_DIR=")

            dispatch("install") shouldBe Run(0, "")

            home.resolve("rules").isDirectory() shouldBe true
        }
    }

    test("a second install keeps the queue") {
        sandbox {
            installElsewhere()
            root.resolve("new/queue.txt").writeText("1\n")

            dispatch("install") shouldBe Run(0, "")

            root.resolve("new/queue.txt").readText() shouldBe "1\n"
        }
    }

    test("a command after install refuses a config without its prompt") {
        sandbox {
            installElsewhere()

            dispatch("status") shouldBe Run(1, "dispatch: config: cannot read PROMPT_FILE $root/new/prompt.md\n")
        }
    }

    test("install refuses a home that it cannot create") {
        sandbox {
            root.resolve("file").writeText("")
            machine("DISPATCH_HOME=$root/file/home")

            val run = dispatch("install")

            run.exitCode shouldBe 1
            run.errors shouldContain "$root/file"
            run.errors shouldEndWith "\ndispatch: could not create the state directories\n"
        }
    }

    test("install refuses a queue that it cannot create") {
        sandbox {
            home.resolve("queue.txt/folder").toFile().mkdirs()

            val run = dispatch("install")

            run.exitCode shouldBe 1
            run.errors shouldContain "$home/queue.txt (Is a directory)"
            run.errors shouldEndWith "\ndispatch: could not create $home/queue.txt\n"
        }
    }
})
