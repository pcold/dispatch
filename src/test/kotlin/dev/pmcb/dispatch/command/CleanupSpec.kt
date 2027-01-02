package dev.pmcb.dispatch.command

import dev.pmcb.dispatch.LinearComment
import dev.pmcb.dispatch.Run
import dev.pmcb.dispatch.git.BRANCH
import dev.pmcb.dispatch.github.EARLY
import dev.pmcb.dispatch.github.FIX
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.summaryOf
import dev.pmcb.dispatch.observed.record
import dev.pmcb.dispatch.push.PushGuard
import dev.pmcb.dispatch.state.Attempt
import dev.pmcb.dispatch.state.Hold
import dev.pmcb.dispatch.state.Parked
import dev.pmcb.dispatch.state.ReviewReset
import dev.pmcb.dispatch.state.SentEvent
import dev.pmcb.dispatch.state.ciReview
import dev.pmcb.dispatch.state.commentOf
import dev.pmcb.dispatch.state.localReview
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.paths.shouldExist
import io.kotest.matchers.paths.shouldNotExist
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import kotlin.concurrent.thread
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.deleteExisting
import kotlin.io.path.deleteRecursively
import kotlin.io.path.readLines
import kotlin.io.path.writeText
import kotlin.time.Instant

private val attempt = Attempt(HEAD, 1, isAskedForEdgeCases = false)
private val parked = Parked(HEAD, "size-limit", "", inputs = null)
private val held = Hold(head = null, isHeld = true)
private val done = Result(0, emptyList(), "")
private const val UNREADABLE_SUMMARY = "<!-- claude-review -->\n**Verdict: CLEAN** at `0123456`"
private const val NEEDS_KEY = "dispatch: cleanup needs LINEAR_API_KEY in the environment\n"
private const val KEPT = "ABC-1: kept local branch $BRANCH because it has unpushed commits"

private fun CommandSandbox.cleanup() = dispatch("cleanup", "ABC-1")

private fun CommandSandbox.branches() =
    git.repository.git("branch", "--list", "dispatch/*", "--format=%(refname:short)")

@OptIn(ExperimentalPathApi::class)
class CleanupSpec : FunSpec({
    test("cleanup removes the worktree and the branch and everything recorded about the ticket") {
        commandSandbox {
            git.prepare()
            sessions.save(record(pid = 41).copy(isDecided = true))
            PushGuard(git.runner, home, "ABC-1").install(worktree)
            pulls += FakePull(ownStatus = "FAILURE")
            recorded(attempt, parked)

            dispatch("cleanup", "1") shouldBe done

            worktree.shouldNotExist()
            branches() shouldBe ""
            git.repository.git("worktree", "list").lines() shouldHaveSize 1
            home.resolve("push-guard/ABC-1").shouldNotExist()
            home.resolve("sessions/ABC-1.json").shouldNotExist()
            stateOf().run { attempt to parked } shouldBe (null to null)
            statuses shouldContainExactly listOf("state=success -f description=not parked")
            log shouldBe "2026-01-02T03:04:05Z ABC-1: cleaned up\n"
            statusOf() shouldStartWith "ABC-1 queued attempt= pid= branch=$BRANCH reviews=0 defects= "
        }
    }

    test("cleanup refuses a running ticket and changes nothing") {
        commandSandbox {
            git.prepare()
            sessions.save(record())
            pulls += FakePull(ownStatus = "FAILURE")
            recorded(attempt)

            cleanup() shouldBe Result(1, emptyList(), "dispatch: ABC-1 is still running\n")

            worktree.shouldExist()
            home.resolve("sessions/ABC-1.json").shouldExist()
            stateOf().attempt shouldBe attempt
            statuses.shouldBeEmpty()
        }
    }

    test("cleanup refuses a ticket until the end of its session is decided, as status does") {
        commandSandbox {
            git.prepare()
            sessions.save(record(pid = 41))
            statusOf() shouldStartWith "ABC-1 running "

            cleanup() shouldBe Result(1, emptyList(), "dispatch: ABC-1 is still running\n")

            worktree.shouldExist()
            home.resolve("sessions/ABC-1.json").shouldExist()
        }
    }

    listOf("1", "abc-1", " ABC-1 ").forEach { argument ->
        test("cleanup accepts the ticket written as '$argument'") {
            commandSandbox {
                git.prepare()

                dispatch("cleanup", argument) shouldBe done

                worktree.shouldNotExist()
            }
        }
    }

    test("cleanup keeps a local branch with unpushed commits and the next worktree continues from it") {
        commandSandbox {
            git.prepare()
            val head = git.commit("a", "1")

            cleanup() shouldBe Result(0, listOf(KEPT), "")

            worktree.shouldNotExist()
            git.prepare()
            git.inWorktree("rev-parse", "HEAD") shouldBe head
        }
    }

    test("cleanup deletes a local branch whose commits are on origin") {
        commandSandbox {
            git.prepare()
            git.commit("a", "1")
            git.push()

            cleanup() shouldBe done

            branches() shouldBe ""
        }
    }

    test("cleanup keeps a local branch that someone commits to during the cleanup") {
        commandSandbox {
            git.prepare()
            git.beforeCommand = { words ->
                if ("remove" in words) {
                    git.beforeCommand = {}
                    git.commit("a", "1")
                }
            }

            cleanup().output shouldBe listOf(KEPT)

            branches() shouldBe BRANCH
        }
    }

    test("cleanup leaves a worktree with uncommitted files and all records in place") {
        commandSandbox {
            git.prepare()
            git.write("unsaved", "x")
            pulls += FakePull(ownStatus = "FAILURE")
            recorded(attempt)

            val result = cleanup()

            result.exitCode shouldBe 1
            result.errors shouldContain "dispatch: ABC-1: worktree left in place: $worktree: "
            result.errors shouldContain "untracked"
            worktree.resolve("unsaved").shouldExist()
            branches() shouldBe BRANCH
            stateOf().attempt shouldBe attempt
            statuses.shouldBeEmpty()
        }
    }

    test("cleanup keeps an untracked file that the git config hides") {
        commandSandbox {
            git.prepare()
            git.repository.git("config", "status.showUntrackedFiles", "no")
            git.write("unsaved", "x")

            cleanup().errors shouldContain "dispatch: ABC-1: worktree left in place: $worktree: "

            worktree.resolve("unsaved").shouldExist()
        }
    }

    listOf(false, true).forEach { isDeleted ->
        test("cleanup keeps a commit that only the worktree has, deleted folder: $isDeleted") {
            commandSandbox {
                git.prepare()
                git.inWorktree("checkout", "-q", "--detach")
                val head = git.commit("a", "1")
                if (isDeleted) worktree.deleteRecursively()

                cleanup().errors shouldContain "worktree has commit $head"

                git.repository.git("worktree", "list", "--porcelain") shouldContain head
            }
        }
    }

    test("cleanup of a worktree that someone deleted forgets it") {
        commandSandbox {
            git.prepare()
            worktree.deleteRecursively()

            cleanup() shouldBe done

            git.repository.git("worktree", "list").lines() shouldHaveSize 1
            branches() shouldBe ""
        }
    }

    test("cleanup leaves a folder that the engine did not create") {
        commandSandbox {
            worktree.createDirectories().resolve("file").writeText("x")
            pulls += FakePull()
            recorded(attempt)

            cleanup() shouldBe done

            worktree.resolve("file").shouldExist()
            stateOf().attempt shouldBe null
        }
    }

    test("cleanup keeps the hold and the history that counts for other tickets") {
        commandSandbox {
            pulls += FakePull()
            val ready = SentEvent(HEAD, "ABC-1-ready-$HEAD", isSent = false)
            val sent = SentEvent(FIX, "ABC-1-ready-$FIX", isSent = true)
            val stuck = SentEvent(HEAD, "ABC-1-stuck-1", isSent = false)
            recorded(attempt, held, ready, sent, stuck)

            cleanup() shouldBe done

            stateOf().run { isHeld to events } shouldBe (true to listOf(sent, stuck))
            status() shouldContain "held: ABC-1 "
        }
    }

    test("cleanup of a ticket without a pull request ends its records on Linear and keeps the hold") {
        commandSandbox {
            linear.issues["ABC-1"] = "started"
            linear.comments +=
                LinearComment("ABC-1", commentOf(listOf(attempt, held)), isMine = true)

            cleanup() shouldBe done

            stateOnIssue().run { attempt to isHeld } shouldBe (null to true)
        }
    }

    test("cleanup ends the records on every pull request of the ticket and on Linear, and keeps the hold there") {
        commandSandbox {
            linear.issues["ABC-1"] = "started"
            linear.comments +=
                LinearComment("ABC-1", commentOf(listOf(held, localReview(FIX, 1))), isMine = true)
            pulls += FakePull(state = "CLOSED")
            pulls += FakePull(number = 8)
            recorded(attempt, parked)
            recorded(localReview(HEAD, 2), pull = 8)

            cleanup() shouldBe done

            home.resolve("local-reviews.jsonl").readLines() shouldHaveSize 2
            comments.getValue(7) shouldContainExactly listOf(commentOf(listOf(attempt, parked)))
            status() shouldContain "held: ABC-1 "
            status() shouldContain "parked: "
            statusOf() shouldStartWith "ABC-1 queued attempt= pid= branch=$BRANCH reviews=0 defects= "
        }
    }

    test("cleanup finds the records on a merged pull request without a ticket file and a branch") {
        commandSandbox {
            home.resolve("tickets/ABC-1.md").deleteExisting()
            pulls += FakePull(state = "MERGED")
            recorded(attempt)

            cleanup() shouldBe done

            stateOf().attempt shouldBe null
        }
    }

    test("cleanup ends the reviews of a branch with another prefix, also after a newer merged pull request") {
        commandSandbox {
            queue("ABC-1")
            pulls += FakePull(branch = "old/abc-1-x")
            recorded(localReview(HEAD, defects = 2))
            pulls += FakePull(number = 9, state = "MERGED")
            recorded(attempt, pull = 9)
            statusOf() shouldContain " reviews=1 defects=2 "

            cleanup() shouldBe done

            statusOf() shouldContain " reviews=0 defects= "
            stateOf(pull = 9).attempt shouldBe null
            home.resolve("local-reviews.jsonl").readLines() shouldHaveSize 1
            cleanup() shouldBe Result(1, emptyList(), "dispatch: no state for ticket 'ABC-1'\n")
        }
    }

    test("cleanup ends the park of a ticket, also if a newer pull request has a branch with another prefix") {
        listOf(true, false).forEach { hasOwnPull ->
            withClue(hasOwnPull) {
                commandSandbox {
                    linear.issues["ABC-1"] = "started"
                    queue("ABC-1")
                    if (hasOwnPull) {
                        pulls += FakePull()
                        recorded(attempt, parked)
                    } else {
                        linear.comments += LinearComment("ABC-1", commentOf(listOf(attempt, parked)), isMine = true)
                    }
                    pulls += FakePull(number = 9, branch = "old/abc-1-x")
                    status() shouldContain "parked: ABC-1 (size-limit) "

                    cleanup() shouldBe done

                    statusOf() shouldStartWith "ABC-1 queued attempt= "
                    cleanup() shouldBe Result(1, emptyList(), "dispatch: no state for ticket 'ABC-1'\n")
                }
            }
        }
    }

    test("cleanup refuses a damaged record or an unreadable review on a branch with another prefix") {
        mapOf(UNREADABLE to "damaged record: ", UNREADABLE_SUMMARY to "the summary of the review cannot be read: ")
            .forEach { (comment, reason) ->
                commandSandbox {
                    git.prepare()
                    pulls += FakePull(number = 9, branch = "old/abc-1-x")
                    comments[9] = mutableListOf(comment)

                    cleanup().errors shouldStartWith "dispatch: ABC-1: could not clean up: $reason"

                    worktree.shouldExist()
                    comments.getValue(9) shouldContainExactly listOf(comment)
                }
            }
    }

    test("cleanup neither reads nor changes a pull request that only its title links") {
        listOf(UNREADABLE, UNREADABLE_SUMMARY, commentOf(listOf(localReview(HEAD, 1)))).forEach { comment ->
            commandSandbox {
                git.prepare()
                pulls += FakePull(number = 9, branch = "other", title = "ABC-1: x")
                comments[9] = mutableListOf(comment)

                cleanup() shouldBe done

                comments.getValue(9) shouldContainExactly listOf(comment)
                home.resolve("local-reviews.jsonl").shouldNotExist()
            }
        }
    }

    test("cleanup ends the reviews of the CI on open and closed pull requests, recorded or not") {
        listOf("OPEN", "CLOSED").forEach { state ->
            withClue(state) {
                commandSandbox {
                    git.prepare()
                    pulls += FakePull(state = state)
                    comments[7] = mutableListOf(summaryOf(HEAD, number = 5, defects = 1))
                    sessions.save(record(pid = 41).copy(isDecided = true))

                    cleanup() shouldBe done

                    queue("ABC-1")
                    statusOf() shouldContain " reviews=0 defects= "
                    git.prepare()
                    push(git.commit("file", "one"), cap = 1) shouldBe Run(0, "")
                    comments.getValue(7)[0] = summaryOf(FIX, number = 6, defects = 2)
                    statusOf() shouldContain " reviews=1 defects=2 "
                }
            }
        }
    }

    test("reviews that ended stay ended after the newest pull request is merged") {
        listOf<CommandSandbox.() -> Unit>(
            { cleanup() shouldBe done },
            { store().write("ABC-1", listOf(7, 9), listOf(ReviewReset(HEAD))) },
        ).forEach { end ->
            commandSandbox {
                queue("ABC-1")
                linear.issues["ABC-1"] = "started"
                linear.comments += LinearComment("ABC-1", commentOf(listOf(localReview(EARLY, 1))), isMine = true)
                pulls += FakePull(state = "CLOSED")
                recorded(localReview(HEAD, 2))
                comments.getValue(7) += summaryOf(HEAD, number = 3, defects = 1)
                pulls += FakePull(number = 9)
                recorded(localReview(FIX, 1), pull = 9)
                statusOf() shouldContain " reviews=6 "

                end()

                statusOf() shouldContain " reviews=0 defects= "
                pulls[1] = FakePull(number = 9, state = "MERGED")
                statusOf() shouldContain " reviews=0 defects= "
            }
        }
    }

    test("cleanup refuses a ticket with a damaged record, because a hold can be in it") {
        commandSandbox {
            git.prepare()
            pulls += FakePull(ownStatus = "FAILURE")
            recorded(attempt)
            comments.getValue(7) += UNREADABLE

            val result = cleanup()

            result.exitCode shouldBe 1
            result.errors shouldStartWith "dispatch: ABC-1: could not clean up: damaged record: "
            worktree.shouldExist()
            stateOf().attempt shouldBe attempt
            statuses.shouldBeEmpty()
        }
    }

    listOf(null, "").forEach { key ->
        listOf(null, "OPEN", "CLOSED", "MERGED").forEach { state ->
            test("cleanup with the LINEAR_API_KEY '$key' changes nothing, pull request: $state") {
                commandSandbox {
                    git.prepare()
                    sessions.save(record(pid = 41).copy(isDecided = true))
                    PushGuard(git.runner, home, "ABC-1").install(worktree)
                    if (state != null) pulls += FakePull(state = state, ownStatus = "FAILURE")
                    if (state != null) recorded(attempt, parked, localReview(HEAD, 1))
                    linear.comments += LinearComment("ABC-1", commentOf(listOf(localReview(FIX, 2))), isMine = true)
                    val before = comments.mapValues { it.value.toList() } to linear.comments.toList()
                    if (key == null) environment -= "LINEAR_API_KEY" else environment["LINEAR_API_KEY"] = key

                    cleanup() shouldBe Result(1, emptyList(), NEEDS_KEY)

                    worktree.shouldExist()
                    branches() shouldBe BRANCH
                    home.resolve("push-guard/ABC-1").shouldExist()
                    home.resolve("sessions/ABC-1.json").shouldExist()
                    home.resolve("local-reviews.jsonl").shouldNotExist()
                    (comments.mapValues { it.value.toList() } to linear.comments.toList()) shouldBe before
                    statuses.shouldBeEmpty()
                    log shouldBe ""
                }
            }
        }
    }

    test("reviews on Linear stay ended after the merge if the first cleanup had no LINEAR_API_KEY") {
        commandSandbox {
            queue("ABC-1")
            linear.issues["ABC-1"] = "started"
            linear.comments += LinearComment("ABC-1", commentOf(listOf(localReview(HEAD, 2))), isMine = true)
            pulls += FakePull()
            environment -= "LINEAR_API_KEY"
            cleanup() shouldBe Result(1, emptyList(), NEEDS_KEY)
            environment["LINEAR_API_KEY"] = "lin_secret"
            statusOf() shouldContain " reviews=1 defects=2 "

            cleanup() shouldBe done

            statusOf() shouldContain " reviews=0 defects= "
            pulls[0] = FakePull(state = "MERGED")
            statusOf() shouldContain " reviews=0 defects= "
        }
    }

    test("a second cleanup has nothing to do, also if the ticket is held") {
        commandSandbox {
            git.prepare()
            pulls += FakePull()
            recorded(attempt, held)
            cleanup() shouldBe done

            cleanup() shouldBe Result(1, emptyList(), "dispatch: no state for ticket 'ABC-1'\n")

            stateOf().isHeld shouldBe true
        }
    }

    listOf("", "{\"ticket\":\"ABC-9\"}\n", "{\"ticket\":\"ABC-9\"}").forEach { before ->
        test("cleanup adds the local reviews to local-reviews.jsonl after '${before.replace("\n", "\\n")}'") {
            commandSandbox {
                if (before.isNotEmpty()) write("local-reviews.jsonl", before)
                pulls += FakePull()
                val repeated =
                    localReview(HEAD, 2).copy(
                        text = "- a.sh:5: \"x\"\n- b",
                        at = Instant.parse("2026-01-02T03:04:05.678Z"),
                        verdict = "BLOCK",
                        model = "opus",
                    )
                recorded(localReview(FIX, 1), ReviewReset(HEAD), repeated, ciReview(7, 1, HEAD, 3))

                cleanup() shouldBe done

                home.resolve("local-reviews.jsonl").readLines().filterNot { "ABC-9" in it } shouldContainExactly
                    listOf(
                        """{"ticket":"ABC-1","head":"$FIX","defects":1,"findings":"","old":true}""",
                        """{"ticket":"ABC-1","time":1.767323045678E9,"head":"$HEAD","verdict":"BLOCK","defects":2,""" +
                            """"model":"opus","findings":"- a.sh:5: \"x\"\n- b"}""",
                    )
                stateOf().run { reviews + pastReviews } shouldContainExactly listOf(ciReview(7, 1, HEAD, 3))
            }
        }
    }

    test("a cleanup that could not end the records is finished by the next one") {
        commandSandbox {
            git.prepare()
            sessions.save(record(pid = 41).copy(isDecided = true))
            pulls += FakePull()
            recorded(attempt, localReview(HEAD, 1))
            refusedCall = { "PATCH" in it }

            cleanup().errors shouldContain "dispatch: ABC-1: could not remove the records: HTTP 502"
            home.resolve("sessions/ABC-1.json").shouldExist()

            refusedCall = { false }
            cleanup() shouldBe done

            home.resolve("local-reviews.jsonl").readLines() shouldHaveSize 1
            stateOf().attempt shouldBe null
            home.resolve("sessions/ABC-1.json").shouldNotExist()
        }
    }

    test("cleanup says that it could not end the commit status") {
        commandSandbox {
            pulls += FakePull(ownStatus = "FAILURE")
            recorded(parked)
            refusedCall = { words -> words.any { "/statuses/" in it } }

            cleanup().output shouldBe
                listOf(
                    "ABC-1: could not end the commit status dispatch/state, " +
                        "which still says that the ticket is parked",
                )
            stateOf().parked shouldBe null
        }
    }

    listOf("nonsense", "XYZ-1", "ABC-0", "../ABC-1", "ABC-1").forEach { argument ->
        test("cleanup refuses '$argument' without anything to clean up") {
            commandSandbox {
                dispatch("cleanup", argument) shouldBe
                    Result(1, emptyList(), "dispatch: no state for ticket '$argument'\n")
                log shouldNotContain "cleaned up"
            }
        }
    }

    test("cleanup without a ticket or with an empty one is refused") {
        commandSandbox {
            val refused = Result(1, emptyList(), "dispatch: no state for ticket ''\n")
            dispatch("cleanup") shouldBe refused
            dispatch("cleanup", "") shouldBe refused
        }
    }

    test("cleanup refuses a ticket while a part of it is unknown") {
        commandSandbox {
            git.prepare()
            write("sessions/ABC-1.json", "{")
            cleanup().errors shouldContain "dispatch: ABC-1: could not clean up: cannot read "

            home.resolve("sessions/ABC-1.json").toFile().delete()
            refusedCall = { true }
            cleanup().errors shouldBe "dispatch: ABC-1: could not clean up: HTTP 502\n"

            worktree.shouldExist()
        }
    }

    test("cleanup does not follow a link in the folder of the push guard") {
        commandSandbox {
            git.prepare()
            val other = git.root.resolve("other").createDirectories()
            other.resolve("file").writeText("x")
            home.resolve("push-guard/ABC-1").createDirectories().resolve("link").createSymbolicLinkPointingTo(other)

            cleanup() shouldBe done

            other.resolve("file").shouldExist()
        }
    }

    test("cleanup waits for a tick and then sees the session that it started") {
        commandSandbox {
            git.prepare()
            whileLocked(home.resolve("tick.lock")) { release ->
                var result: Result? = null
                val command = thread { result = cleanup() }
                eventually { "a tick or another command is running, so cleanup waits" in "$errors" }
                sessions.save(record())

                release()
                command.join()

                result?.errors.orEmpty() shouldContain "dispatch: ABC-1 is still running"
                worktree.shouldExist()
            }
        }
    }
})
