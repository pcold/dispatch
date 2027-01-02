package dev.pmcb.dispatch.command

import dev.pmcb.dispatch.Run
import dev.pmcb.dispatch.git.BRANCH
import dev.pmcb.dispatch.github.EARLY
import dev.pmcb.dispatch.github.FIX
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.summaryOf
import dev.pmcb.dispatch.observed.record
import dev.pmcb.dispatch.state.Attempt
import dev.pmcb.dispatch.state.CleanedUp
import dev.pmcb.dispatch.state.Hold
import dev.pmcb.dispatch.state.Parked
import dev.pmcb.dispatch.state.ReadyMark
import dev.pmcb.dispatch.state.ReportStage
import dev.pmcb.dispatch.state.Reported
import dev.pmcb.dispatch.state.ReviewReset
import dev.pmcb.dispatch.state.StateRecord
import dev.pmcb.dispatch.state.ciReview
import dev.pmcb.dispatch.state.localReview
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlin.io.path.createDirectories
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import java.time.Instant as JavaInstant

private val confirmed = Reported(HEAD, 7, ReportStage.READY_TO_MERGE)
private val held = Hold(head = null, isHeld = true)

private fun attempt(number: Int) = Attempt(HEAD, number, isAskedForEdgeCases = false)

private fun parked(rule: String, detail: String = "") = Parked(HEAD, rule, detail, inputs = null)

private fun CommandSandbox.listedTickets() = status().filter { "attempt=" in it }.map { it.substringBefore(' ') }

private fun CommandSandbox.shownReviews(): Pair<Int, List<Int>> {
    val (count, defects) = Regex("reviews=(\\d+) defects=([\\d,]+) ").find(statusOf()).shouldNotBeNull().destructured
    return count.toInt() to defects.split(",").map { it.toInt() }
}

class StatusSpec : FunSpec({
    test("status of an engine without tickets shows that nothing runs") {
        commandSandbox {
            dispatch("status") shouldBe
                Result(
                    0,
                    listOf(
                        "tick: not registered",
                        "last tick: never",
                        "running: 0 of 1",
                        "queued: ",
                        "held: ",
                        "parked: ",
                    ),
                    "",
                )
            log shouldBe ""
        }
    }

    test("status shows a queued ticket without an attempt or a branch") {
        commandSandbox {
            queue("ABC-1")

            status() shouldContain "queued: ABC-1 "
            statusOf() shouldBe "ABC-1 queued attempt= pid= branch= reviews=0 defects= "
        }
    }

    test("status shows a running ticket with its pid and attempt") {
        commandSandbox {
            git.prepare()
            sessions.save(record())

            status() shouldContain "running: 1 of 1"
            statusOf() shouldBe "ABC-1 running attempt=2 pid=42 branch=$BRANCH reviews=0 defects= "
        }
    }

    test("status shows a ticket whose session ended as waiting without a pid") {
        commandSandbox {
            git.prepare()
            sessions.save(record(boot = "boot-1").copy(isDecided = true))

            status() shouldContain "running: 0 of 1"
            statusOf() shouldBe "ABC-1 waiting attempt= pid= branch=$BRANCH reviews=0 defects= "
        }
    }

    test("status shows a ticket as running until the end of its session is decided") {
        commandSandbox {
            git.prepare()
            sessions.save(record(pid = 41))

            status() shouldContain "running: 1 of 1"
            statusOf() shouldBe "ABC-1 running attempt=2 pid=41 branch=$BRANCH reviews=0 defects= "
        }
    }

    listOf(
        "done" to Reported(HEAD, 7, ReportStage.DONE),
        "in_review" to Reported(HEAD, 7, ReportStage.IN_REVIEW),
        "ready_to_merge" to confirmed,
    ).forEach { (status, mark) ->
        test("status shows a pull request as $status") {
            commandSandbox {
                pulls += FakePull()
                recorded(attempt(3), mark)
                sessions.save(record(pid = 41).copy(isDecided = true))

                statusOf() shouldBe "ABC-1 $status attempt=3 pid= branch=$BRANCH reviews=0 defects= "
            }
        }
    }

    test("the mark of the engine alone is no report") {
        commandSandbox {
            pulls += FakePull()
            recorded(attempt(3), ReadyMark(HEAD, 7, previous = null))

            statusOf() shouldNotContain "ready_to_merge"
        }
    }

    test("status shows a merged ticket until its worktree is removed") {
        commandSandbox {
            git.prepare()
            pulls += FakePull(state = "MERGED")
            queue("ABC-1")

            statusOf() shouldStartWith "ABC-1 merged "
            git.forgetWorktree()
            statusOf() shouldStartWith "ABC-1 removed "
        }
    }

    test("status shows why a ticket is parked or stuck in one line") {
        commandSandbox {
            pulls += FakePull()
            recorded(parked("awaiting-human", "Which\nkey?"))
            queue("ABC-2")

            status() shouldContain "parked: ABC-1 (awaiting-human: Which key?) "
            statusOf() shouldBe
                "ABC-1 parked attempt= pid= branch=$BRANCH reviews=0 defects= awaiting-human: Which key?"
            statusOf("ABC-2") shouldBe "ABC-2 stuck attempt= pid= branch= reviews=0 defects= no ticket file"
        }
    }

    test("status shows the count of the reviews and the last five defects") {
        commandSandbox {
            pulls += FakePull()
            val reviews = (1..6).map { localReview("$it".repeat(40), defects = it) }
            recorded(*reviews.toTypedArray<StateRecord>())

            statusOf() shouldContain " reviews=6 defects=2,3,4,5,6 "
        }
    }

    test("status counts the reviews of the CI as the push guard does and shows them in the order of the history") {
        commandSandbox {
            pulls += FakePull()
            val ofCi = ciReview(pulls.last().number, number = 5, EARLY, defects = 2)
            recorded(localReview(EARLY, defects = 0), localReview(HEAD, defects = 1), ofCi)

            statusOf() shouldContain " reviews=7 defects=0,2,1 "
        }
    }

    test("status does not count the reviews of a merged pull request") {
        commandSandbox {
            pulls += FakePull(state = "MERGED")
            recorded(attempt(2), localReview(EARLY, defects = 3), ciReview(7, number = 4, HEAD, defects = 2))
            comments.getValue(7) += summaryOf(FIX, number = 5, defects = 1)
            pulls += FakePull(number = 8)
            recorded(localReview(HEAD, defects = 1), pull = 8)

            statusOf() shouldContain " attempt=2 "
            statusOf() shouldContain " reviews=1 defects=1 "
        }
    }

    test("status does not count the reviews of a pull request that only its title links to the ticket") {
        commandSandbox {
            git.prepare()
            pulls += FakePull(branch = "old/abc-1-x")
            recorded(localReview(EARLY, defects = 2))
            comments.getValue(7) += summaryOf(HEAD, number = 2, defects = 1)
            pulls += FakePull(number = 8, branch = "other", title = "ABC-1: x")
            recorded(localReview(HEAD, defects = 9), pull = 8)
            pulls += FakePull(number = 9, branch = "other", title = "ABC-1: x")
            comments[9] = mutableListOf(UNREADABLE)

            val result = dispatch("status")

            result.errors shouldBe ""
            result.output.last() shouldContain " reviews=3 defects=2,1 "
        }
    }

    test("status shows a review of the CI that no push has recorded and does not record it") {
        commandSandbox {
            git.prepare()
            pulls += FakePull(state = "CLOSED")
            comments[7] = mutableListOf(summaryOf(HEAD, number = 2, defects = 1))

            repeat(2) { statusOf() shouldContain " reviews=2 defects=1 " }
            comments.getValue(7).size shouldBe 1
        }
    }

    test("status does not show the reviews while the summary of one cannot be read") {
        commandSandbox {
            pulls += FakePull()
            recorded(attempt(2), localReview(HEAD, defects = 1))
            comments.getValue(7) += "<!-- claude-review -->\n**Verdict: CLEAN** at `0123456`"

            val result = dispatch("status")

            result.errors shouldContain "the reviews of ABC-1: the summary of the review cannot be read: https://"
            result.output.last() shouldContain " attempt=2 "
            result.output.last() shouldContain " reviews= defects= "
        }
    }

    test("status names the damaged record of a branch with another prefix") {
        commandSandbox {
            git.prepare()
            pulls += FakePull(branch = "old/abc-1-x")
            comments[7] = mutableListOf(UNREADABLE)

            val result = dispatch("status")

            result.errors shouldContain "the reviews of ABC-1: the record of its reviews is damaged: https://"
            result.output.last() shouldContain " reviews= defects= "
        }
    }

    test("status and the push guard agree about the reviews of a ticket") {
        val ofCi = ciReview(7, number = 2, HEAD, defects = 2)
        val cases =
            mapOf<String, CommandSandbox.() -> Unit>(
                "a merged pull request" to {
                    pulls += FakePull(number = 6, state = "MERGED")
                    recorded(localReview(EARLY, defects = 3), localReview(FIX, defects = 2), pull = 6)
                    pulls += FakePull()
                    recorded(localReview(HEAD, defects = 0))
                },
                "a pull request linked only by its title" to {
                    pulls += FakePull(branch = "old/abc-1-x")
                    recorded(localReview(HEAD, defects = 1))
                    pulls += FakePull(number = 9, branch = "other", title = "ABC-1: x")
                    recorded(localReview(FIX, defects = 0), ReviewReset(FIX), pull = 9)
                },
                "open and closed ones with a review that nobody has recorded" to {
                    pulls += FakePull(number = 6, state = "CLOSED")
                    recorded(localReview(EARLY, defects = 0), pull = 6)
                    pulls += FakePull()
                    comments[7] = mutableListOf(summaryOf(FIX, number = 3, defects = 1))
                },
                "a late review of the CI about an older head" to {
                    pulls += FakePull()
                    recorded(localReview(HEAD, defects = 0), localReview(FIX, defects = 0), ofCi)
                },
                "reviews before a reset" to {
                    pulls += FakePull()
                    recorded(localReview(EARLY, defects = 1), ofCi, ReviewReset(HEAD), localReview(FIX, defects = 1))
                    comments.getValue(7) += summaryOf(HEAD, number = 3, defects = 0)
                },
                "a fork" to {
                    pulls += FakePull(number = 6, isFork = true)
                    recorded(localReview(EARLY, defects = 1), pull = 6)
                    pulls += FakePull()
                    recorded(localReview(HEAD, defects = 0))
                },
            )
        cases.forEach { (case, arrange) ->
            withClue(case) {
                commandSandbox {
                    git.prepare()
                    arrange()
                    val (count, defects) = shownReviews()
                    val found = if (defects.last() > 0) ", and the last one found a DEFECT" else ""

                    push(git.commit("file", "one"), cap = count + 1) shouldBe Run(0, "")
                    push(git.commit("file", "two"), cap = count).errors shouldStartWith
                        "dispatch: refused to push, because all $count reviews are used (REVIEW_CAP)$found. "
                    shownReviews() shouldBe (count to defects)
                }
            }
        }
    }

    test("status shows holds and parks that are recorded on Linear") {
        commandSandbox {
            linear.issues["ABC-1"] = "started"
            dispatch("hold", "1")
            queue("ABC-1")

            status() shouldContain "held: ABC-1 "
            statusOf() shouldStartWith "ABC-1 queued "
        }
    }

    test("status shows nothing that was recorded before a cleanup but the hold") {
        commandSandbox {
            pulls += FakePull()
            recorded(attempt(3), localReview(HEAD, 1), held, parked("size-limit"), CleanedUp(head = null))

            status() shouldContain "parked: "
            status() shouldContain "held: ABC-1 "
            statusOf() shouldStartWith "ABC-1 queued attempt= pid= branch=$BRANCH reviews=0 defects= "
        }
    }

    test("status reads the queue without comments and blank lines") {
        commandSandbox {
            queue("# later", "", "  ", "  # ABC-9", " abc-3 ", "2\r", "ABC-3", "ABC-4 # x", "XYZ-5", "ABC-10")

            status() shouldContain "queued: abc-3 2 ABC-3 ABC-4 # x XYZ-5 ABC-10 "
            listedTickets() shouldContainExactly listOf("ABC-10", "ABC-2", "ABC-3")
        }
    }

    test("status reads a queue with bytes that are not UTF-8") {
        commandSandbox {
            home.resolve("queue.txt").writeBytes("# sp\u00e4ter\nABC-2\n".toByteArray(Charsets.ISO_8859_1))

            dispatch("status").exitCode shouldBe 0
            status() shouldContain "queued: ABC-2 "
        }
    }

    test("status shows the records of every pull request of the branch") {
        commandSandbox {
            pulls += FakePull(state = "CLOSED")
            pulls += FakePull(number = 8)
            recorded(attempt(2), parked("size-limit"))

            statusOf() shouldBe "ABC-1 parked attempt=2 pid= branch=$BRANCH reviews=0 defects= size-limit"
        }
    }

    test("status shows a ticket with a damaged record as unknown and names the comment") {
        commandSandbox {
            pulls += FakePull()
            recorded(attempt(2), parked("size-limit"))
            comments.getValue(7) += UNREADABLE

            val result = dispatch("status")

            result.errors shouldContain "could not read the records of ABC-1: damaged record: "
            result.output.last() shouldStartWith
                "ABC-1 unknown attempt= pid= branch=$BRANCH reviews= defects= damaged record: https://"
            result.output.last() shouldContain "#issuecomment-7001"
        }
    }

    test("status without LINEAR_API_KEY says that records on Linear are missing") {
        commandSandbox {
            queue("ABC-1")
            environment -= "LINEAR_API_KEY"

            val result = dispatch("status")

            result.errors shouldBe "dispatch: LINEAR_API_KEY is missing, so holds and parks on Linear do not show\n"
            result.output.last() shouldStartWith "ABC-1 queued "
        }
    }

    test("status lists the tickets of worktrees and no other folder") {
        commandSandbox {
            val folders = git.root.resolve("wt").createDirectories()
            val names = listOf("abc-2", "ABC-5x", "xyz-3", "4", "abc-0", "abc-6-x")
            names.forEach { folders.resolve(it).createDirectories() }

            listedTickets() shouldContainExactly listOf("ABC-2")
        }
    }

    test("status lists the open pull requests with a branch of the engine") {
        commandSandbox {
            val others = listOf("dispatch/abc-4", "other/abc-5-x", "dispatch/xyz-6-x", "dispatch/ABC-7-x", "x")
            (others + "dispatch/abc-3-x").forEachIndexed { index, branch ->
                pulls +=
                    FakePull(number = index + 1, branch = branch)
            }
            pulls += FakePull(number = 20, branch = "dispatch/abc-8-x", isFork = true)

            listedTickets() shouldContainExactly listOf("ABC-3")
        }
    }

    test("status shows the time of the last tick from its lock file") {
        commandSandbox {
            val lock = home.resolve("tick.lock")
            lock.writeText("")
            status() shouldContain "last tick: never"

            lock.writeText("42\n")
            Files.setLastModifiedTime(lock, FileTime.from(JavaInstant.parse("2026-01-02T03:00:00.9Z")))
            dispatch("hold", "2")

            status() shouldContain "last tick: 2026-01-02T03:00:00Z"
        }
    }

    listOf("Library/LaunchAgents" to "plist", ".config/systemd/user" to "timer").forEach { (folder, ending) ->
        test("status finds the schedule of this machine file in $folder") {
            commandSandbox {
                val folders = git.root.resolve("home").resolve(folder).createDirectories()
                val schedule = folders.resolve("${scheduleName(machineFile)}.$ending")
                val other = git.root.resolve("other.sh").also { it.writeText("") }
                folders.resolve("${scheduleName(other)}.$ending").writeText("")
                status() shouldContain "tick: not registered"

                schedule.writeText("")
                status() shouldContain "tick: registered"

                schedule.deleteExisting()
                status() shouldContain "tick: not registered"
            }
        }
    }

    test("a machine file has one schedule name through each of its paths") {
        commandSandbox {
            val link = git.root.resolve("link.sh").createSymbolicLinkPointingTo(machineFile)

            scheduleName(link) shouldBe scheduleName(machineFile)
            scheduleName(git.root.resolve("wt/../machine.sh").also { git.prepare() }) shouldBe scheduleName(machineFile)
        }
    }

    test("status goes on without an answer from GitHub and says what is unknown") {
        commandSandbox {
            git.prepare()
            refusedCall = { true }

            val result = dispatch("status")

            result.exitCode shouldBe 0
            result.errors shouldContain "could not list the open pull requests: HTTP 502"
            result.output.last() shouldBe "ABC-1 unknown attempt= pid= branch=$BRANCH reviews= defects= HTTP 502"
        }
    }

    test("a damaged session record takes a slot and keeps its ticket unknown") {
        commandSandbox {
            write("sessions/ABC-1.json", "{")

            status() shouldContain "running: 1 of 1"
            statusOf() shouldStartWith "ABC-1 unknown attempt= pid= branch= reviews=0 defects= cannot read "
        }
    }

    test("session records that cannot be read keep the number of running tickets unknown") {
        commandSandbox {
            write("sessions", "")
            queue("ABC-1")

            status() shouldContain "running: unknown of 1"
            statusOf() shouldStartWith "ABC-1 unknown "
        }
    }

    test("status does not wait for a tick") {
        commandSandbox {
            whileLocked(home.resolve("tick.lock")) {
                dispatch("status").run { exitCode to errors } shouldBe (0 to "")
            }
        }
    }
})
