package dev.pmcb.dispatch

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.paths.shouldNotExist
import io.kotest.matchers.shouldBe

private const val USAGE =
    "dispatch: usage: dispatch.sh <machine file> install|run|once|status|cleanup|hold|release <ticket>\n"

class CliSpec : FunSpec({
    test("a missing command prints the usage and exits 1") {
        sandbox {
            dispatchWith(emptyList()) shouldBe Run(1, USAGE)
            dispatch() shouldBe Run(1, USAGE)

            runner.commands.shouldBeEmpty()
        }
    }

    test("an unknown command prints the usage and exits 1") {
        sandbox {
            dispatch("install")

            dispatch("bogus") shouldBe Run(1, USAGE)
        }
    }

    test("an unknown command does not fetch") {
        sandbox {
            git.fetchedConfig = git.publishedConfig
            git.fetchError = "fatal: no connection\n"

            dispatch("bogus") shouldBe Run(1, USAGE)

            runner.commands.none { "fetch" in it.words } shouldBe true
        }
    }

    test("an unknown command creates nothing") {
        sandbox {
            git.fetchedConfig = git.publishedConfig

            dispatch("bogus") shouldBe Run(1, USAGE)

            home.shouldNotExist()
        }
    }

    listOf("run", "once", "status", "cleanup", "hold", "release").forEach { command ->
        test("$command is not ported yet") {
            sandbox {
                git.fetchedConfig = git.publishedConfig

                dispatch(command, "ABC-1") shouldBe Run(1, "dispatch: not ported yet: $command\n")

                home.shouldNotExist()
            }
        }
    }
})
