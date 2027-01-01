package dev.pmcb.dispatch.command

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlin.concurrent.thread
import kotlin.io.path.deleteExisting

class HoldSpec : FunSpec({
    test("hold and release are recorded on the pull request") {
        commandSandbox {
            pulls += FakePull()

            dispatch("hold", "ABC-1") shouldBe Result(0, emptyList(), "")
            stateOf().isHeld shouldBe true
            status() shouldContain "held: ABC-1 "

            dispatch("release", "ABC-1") shouldBe Result(0, emptyList(), "")
            stateOf().isHeld shouldBe false
            status() shouldContain "held: "

            linear.comments.shouldBeEmpty()
            log shouldBe "2026-01-02T03:04:05Z ABC-1: hold\n2026-01-02T03:04:05Z ABC-1: release\n"
        }
    }

    test("the hold of a ticket without a pull request is on its Linear issue until it is released") {
        commandSandbox {
            linear.issues["ABC-1"] = "started"
            dispatch("hold", "ABC-1").exitCode shouldBe 0
            stateOnIssue().isHeld shouldBe true

            pulls += FakePull()
            dispatch("release", "ABC-1").exitCode shouldBe 0

            stateOf().isHeld shouldBe false
            status() shouldContain "held: "
        }
    }

    test("a release without LINEAR_API_KEY is refused, because the hold can be on Linear") {
        commandSandbox {
            linear.issues["ABC-1"] = "started"
            dispatch("hold", "ABC-1").exitCode shouldBe 0
            environment -= "LINEAR_API_KEY"

            dispatch("release", "ABC-1") shouldBe
                Result(1, emptyList(), "dispatch: ABC-1: could not release: LINEAR_API_KEY is missing\n")

            stateOnIssue().isHeld shouldBe true
        }
    }

    test("a release without LINEAR_API_KEY on a pull request ends the hold on Linear") {
        commandSandbox {
            linear.issues["ABC-1"] = "started"
            dispatch("hold", "ABC-1").exitCode shouldBe 0
            pulls += FakePull()

            environment -= "LINEAR_API_KEY"
            dispatch("release", "ABC-1").exitCode shouldBe 0

            environment["LINEAR_API_KEY"] = "lin_secret"
            status() shouldContain "held: "
        }
    }

    test("a hold lasts when another pull request follows on the branch, until it is released there") {
        commandSandbox {
            pulls += FakePull()
            dispatch("hold", "ABC-1").exitCode shouldBe 0
            pulls[0] = FakePull(state = "CLOSED")
            pulls += FakePull(number = 8)
            pulls += FakePull(number = 9, isFork = true)
            status() shouldContain "held: ABC-1 "

            dispatch("release", "ABC-1").exitCode shouldBe 0

            stateOf(pull = 8).hold?.isHeld shouldBe false
            comments.keys shouldBe setOf(7, 8)
            status() shouldContain "held: "
        }
    }

    test("a hold on a closed pull request is found and released without a branch and a ticket file") {
        commandSandbox {
            pulls += FakePull()
            dispatch("hold", "ABC-1").exitCode shouldBe 0
            pulls[0] = FakePull(state = "CLOSED")
            home.resolve("tickets/ABC-1.md").deleteExisting()
            queue("ABC-1")
            status() shouldContain "held: ABC-1 "

            dispatch("release", "ABC-1").exitCode shouldBe 0
            stateOf().hold?.isHeld shouldBe false

            dispatch("hold", "ABC-1").exitCode shouldBe 0
            stateOf().isHeld shouldBe true
            linear.comments.shouldBeEmpty()
        }
    }

    test("a hold is found on a new pull request that the search of GitHub does not list yet") {
        commandSandbox {
            pulls += FakePull(isInSearch = false)

            dispatch("hold", "ABC-1").exitCode shouldBe 0

            stateOf().isHeld shouldBe true
            status() shouldContain "held: ABC-1 "
        }
    }

    test("a hold lasts when the ticket gets another title") {
        commandSandbox {
            pulls += FakePull()
            dispatch("hold", "ABC-1").exitCode shouldBe 0

            ticket("ABC-1", "Another title\n")
            queue("ABC-1")

            status() shouldContain "held: ABC-1 "
        }
    }

    test("a repeated hold or release records nothing") {
        commandSandbox {
            pulls += FakePull()
            dispatch("release", "ABC-1").exitCode shouldBe 0
            comments.keys.shouldBeEmpty()

            repeat(2) { dispatch("hold", "ABC-1").exitCode shouldBe 0 }

            comments.getValue(7).single().lines().filter { it.startsWith("{") } shouldHaveSize 1
        }
    }

    test("a release is recorded again after a damaged record") {
        commandSandbox {
            pulls += FakePull()
            comments[7] = mutableListOf(UNREADABLE)

            dispatch("release", "ABC-1").exitCode shouldBe 0

            stateOf().hold?.isHeld shouldBe false
        }
    }

    listOf("1", "abc-1", " ABC-1 ").forEach { argument ->
        test("hold accepts the ticket written as '$argument'") {
            commandSandbox {
                pulls += FakePull()

                dispatch("hold", argument).exitCode shouldBe 0

                stateOf().isHeld shouldBe true
            }
        }
    }

    listOf("", "nonsense", "XYZ-1", "ABC-0", "ABC-", "../ABC-1", "ABC-1 ABC-2").forEach { argument ->
        test("hold and release refuse '$argument', which is no ticket") {
            commandSandbox {
                listOf("hold", "release").forEach {
                    dispatch(it, argument) shouldBe Result(1, emptyList(), "dispatch: not a ABC ticket: '$argument'\n")
                }
                linear.posts.shouldBeEmpty()
            }
        }
    }

    test("a missing ticket is refused like an empty one") {
        commandSandbox {
            dispatch("hold").errors shouldBe "dispatch: not a ABC ticket: ''\n"
        }
    }

    test("a hold that cannot be recorded is refused with the reason") {
        commandSandbox {
            dispatch("hold", "ABC-1").errors shouldContain "ABC-1: could not hold: Entity not found: Issue"

            environment -= "LINEAR_API_KEY"
            dispatch("hold", "ABC-1").exitCode shouldBe 1

            pulls += FakePull()
            refusedCall = { true }
            dispatch("hold", "ABC-1") shouldBe Result(1, emptyList(), "dispatch: ABC-1: could not hold: HTTP 502\n")
            log shouldBe ""
        }
    }

    test("hold and release wait for a tick and say so") {
        commandSandbox {
            pulls += FakePull()
            whileLocked(home.resolve("tick.lock")) { release ->
                var result: Result? = null
                val command = thread { result = dispatch("hold", "ABC-1") }
                eventually { "a tick or another command is running, so hold waits" in "$errors" }
                comments.keys.shouldBeEmpty()

                release()
                command.join()

                result?.exitCode shouldBe 0
                stateOf().isHeld shouldBe true
            }
        }
    }
})
