package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.LinearComment
import dev.pmcb.dispatch.Run
import dev.pmcb.dispatch.command.UNREADABLE
import dev.pmcb.dispatch.command.whileLocked
import dev.pmcb.dispatch.git.BRANCH
import dev.pmcb.dispatch.github.EARLY
import dev.pmcb.dispatch.github.FIX
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.comment
import dev.pmcb.dispatch.github.own
import dev.pmcb.dispatch.github.review
import dev.pmcb.dispatch.github.summaryOf
import dev.pmcb.dispatch.github.thread
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.state.ReviewReset
import dev.pmcb.dispatch.state.ciReview
import dev.pmcb.dispatch.state.commentOf
import dev.pmcb.dispatch.state.localReview
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.io.path.exists
import kotlin.io.path.readText

private const val STOP = "End with DISPATCH_RESULT: parked review-cap\n"
private const val UNKNOWN =
    "dispatch: refused to push to origin: could not read or record the reviews of ABC-1. Push again.\n"
private const val LOCAL_REVIEW =
    "dispatch: refused to push to origin: this hook cannot run the local review (LOCAL_REVIEW) yet\n"

private fun used(cap: Int, foundDefect: Boolean = false): Run {
    val found = if (foundDefect) ", and the last one found a DEFECT" else ""
    return Run(1, "dispatch: refused to push, because all $cap reviews are used (REVIEW_CAP)$found. $STOP")
}

private fun notOfTicket(branch: String) =
    Run(
        1,
        "dispatch: refused to push to $branch, because it is not a branch of ABC-1. Push to the ticket's own branch.\n",
    )

private fun capSandbox(cap: Int, test: PushSandbox.() -> Unit) =
    pushSandbox {
        environment["DISPATCH_REVIEW_CAP"] = "$cap"
        test()
    }

class ReviewCapSpec : FunSpec({
    test("the reviews of open and closed pull requests count together") {
        capSandbox(cap = 4) {
            record(gitHub.pull(7, state = "CLOSED"), localReview(HEAD, defects = 0))
            gitHub.summary(gitHub.pulls.last(), summaryOf(HEAD, number = 2, defects = 0))
            push(commit("one")) shouldBe Run(0, "")
            gitHub.summary(gitHub.pull(8), summaryOf(FIX, number = 1, defects = 0))
            push(commit("two")) shouldBe used(4)
            refused.readText() shouldBe "all 4 reviews are used (REVIEW_CAP)\n"
            counted().size shouldBe 1
        }
    }

    test("a merged pull request, a fork and another ticket do not count") {
        capSandbox(cap = 1) {
            gitHub.pull(5, state = "MERGED")
            gitHub.pull(6, isFork = true)
            gitHub.pull(7, branch = "dispatch/abc-12-x", title = "ABC-12: x")
            gitHub.pulls.forEach { gitHub.summary(it, summaryOf(HEAD, number = 3, defects = 1)) }
            push(commit("x")) shouldBe Run(0, "")
        }
    }

    test("a pull request of another branch does not count, also if its title names the ticket") {
        listOf("other", "dispatch/abc-12-x").forEach { branch ->
            capSandbox(cap = 1) {
                val linked = gitHub.pull(7, branch = branch, title = "ABC-1: x")
                record(linked, localReview(HEAD, defects = 1))
                gitHub.summary(linked, summaryOf(HEAD, 1, defects = 1))
                gitHub.comment(gitHub.pull(8, branch = branch, title = "ABC-1: x")) { own(UNREADABLE, it) }
                push(commit("x")) shouldBe Run(0, "")
            }
        }
    }

    test("a pull request counts if its branch names the ticket, with any prefix and title") {
        capSandbox(cap = 1) {
            gitHub.summary(gitHub.pull(7, branch = "old/ABC-1-x", title = "ABC-2: x"), summaryOf(HEAD, 1, defects = 0))
            push(commit("x")) shouldBe used(1)
        }
    }

    test("reviews on every page of the pull requests count") {
        capSandbox(cap = 5) {
            (1..5).forEach { gitHub.summary(gitHub.pull(it, state = "CLOSED"), summaryOf(HEAD, 1, defects = 0)) }
            push(commit("x")) shouldBe used(5)
        }
    }

    test("the reviews count after the local branch was renamed or deleted") {
        listOf(
            listOf("branch", "-m", "renamed"),
            listOf("branch", "-m", "dispatch/abc-1-new"),
            listOf("checkout", "-q", "--detach"),
        ).forEach { change ->
            capSandbox(cap = 2) {
                record(gitHub.pull(7), localReview(HEAD, defects = 0))
                gitHub.summary(gitHub.pulls.last(), summaryOf(HEAD, number = 1, defects = 0))
                val head = commit("x")
                git.inWorktree(*change.toTypedArray())
                if ("--detach" in change) git.repository.git("branch", "-D", BRANCH)
                withClue(change) { pushRefs(line(head, "refs/heads/dispatch/abc-1-new")) shouldBe used(2) }
            }
        }
    }

    test("the records stay with the ticket after its branch on GitHub was renamed") {
        capSandbox(cap = 2) {
            val old = gitHub.pull(7, state = "CLOSED", branch = "dispatch/abc-1-old")
            gitHub.summary(old, summaryOf(HEAD, number = 1, defects = 0))
            push(commit("one")) shouldBe Run(0, "")
            val new = gitHub.pull(8, branch = "dispatch/abc-1-new")
            gitHub.summary(new, summaryOf(FIX, number = 1, defects = 1))
            push(commit("two")) shouldBe used(2, foundDefect = true)
            listOf(old, new).map { it.records().size }.shouldContainExactly(1, 1)
        }
    }

    test("a push to a branch of another ticket or of none is refused") {
        pushSandbox {
            val head = commit("x")
            listOf("other", "dispatch/abc-12-x", "abc-1-x", "dispatch/abc-1", "dispatch/xabc-1-x").forEach {
                pushRefs(line(head, "refs/heads/$it")) shouldBe notOfTicket(it)
                pushRefs(line(GONE, "refs/heads/$it", "(delete)")) shouldBe notOfTicket(it)
                pushRefs(line(head), line(head, "refs/heads/$it")) shouldBe notOfTicket(it)
            }
            counted().shouldBeEmpty()
        }
    }

    test("a push to a branch of the ticket is allowed in any case") {
        pushSandbox {
            pushRefs(line(commit("x"), "refs/heads/someone/ABC-1-x")) shouldBe Run(0, "")
        }
    }

    val kinds = listOf("local", "CI").flatMap { first -> listOf("local", "CI").map { first to it } }
    val results = listOf(0, 1).flatMap { first -> listOf(0, 1).map { first to it } }
    kinds.forEach { (first, second) ->
        test("the refusal at the cap names a DEFECT of the last review: $first and then $second") {
            results.forEach { (before, now) ->
                capSandbox(cap = 2) {
                    val pull = gitHub.pull(7)
                    val isCi = first == "CI"
                    record(pull, if (isCi) ciReview(7, 1, HEAD, before) else localReview(HEAD, before))
                    if (isCi) gitHub.summary(pull, summaryOf(HEAD, number = 1, defects = before))
                    if (second == "CI") {
                        gitHub.summary(pull, summaryOf(FIX, number = if (isCi) 2 else 1, defects = now))
                    } else {
                        record(pull, localReview(FIX, now))
                    }
                    withClue("$before and $now") { push(commit("x")) shouldBe used(2, foundDefect = now > 0) }
                }
            }
        }
    }

    test("a late review of the CI about an older head is not the last review") {
        listOf(0 to 1, 1 to 0).forEach { (local, ci) ->
            capSandbox(cap = 3) {
                record(gitHub.pull(7), localReview(HEAD, defects = 1), localReview(FIX, local))
                gitHub.summary(gitHub.pulls.last(), summaryOf(HEAD, number = 1, defects = ci))
                push(commit("x")) shouldBe used(3, foundDefect = local > 0)
            }
        }
    }

    test("reviews before a reset do not count and later ones do") {
        capSandbox(cap = 1) {
            val pull = gitHub.pull(7)
            record(pull, localReview(HEAD, 1), ciReview(7, 2, HEAD, defects = 1), ReviewReset(HEAD))
            gitHub.summary(pull, summaryOf(HEAD, number = 2, defects = 1))
            push(commit("one")) shouldBe Run(0, "")
            gitHub.summary(pull, summaryOf(FIX, number = 3, defects = 0))
            push(commit("two")) shouldBe used(1)
        }
    }

    test("a review of the CI counts with more than 100 later comments") {
        capSandbox(cap = 1) {
            val pull = gitHub.pull(7)
            gitHub.summary(pull, summaryOf(HEAD, number = 1, defects = 1))
            repeat(120) { number -> gitHub.comment(pull) { comment("Comment $number", it) } }
            push(commit("x")) shouldBe used(1, foundDefect = true)
        }
    }

    test("a recorded review counts after its summary is gone") {
        capSandbox(cap = 2) {
            val pull = gitHub.pull(7)
            gitHub.summary(pull, summaryOf(HEAD, number = 2, defects = 0))
            push(commit("one")) shouldBe used(2)
            pull.comments.removeAll { "claude-review" in it.second }
            push(commit("two")) shouldBe used(2)
        }
    }

    test("a push of the same head records its review and is not refused at the cap") {
        capSandbox(cap = 1) {
            val head = commit("x")
            push(head) shouldBe Run(0, "")
            gitHub.summary(gitHub.pull(7), summaryOf(head, number = 1, defects = 0))
            push(head) shouldBe Run(0, "")
            gitHub.pulls.last().records().size shouldBe 1
            push(commit("y")) shouldBe used(1)
        }
    }

    test("a push is refused while the data of GitHub is incomplete") {
        val changes =
            mapOf<String, PushSandbox.() -> Unit>(
                "a page of the pull requests is missing" to { gitHub.isLastPageMissing = true },
                "did not list all threads" to { gitHub.pulls.last().threadCount = 101 },
                "the summary of the review cannot be read: https://" to {
                    gitHub.summary(gitHub.pulls.last(), "<!-- claude-review -->\n**Verdict: CLEAN** at `0123456`")
                },
                "HTTP 502" to { gitHub.outcomeOf = { Outcome(1, errors = "HTTP 502\n") } },
                "gh printed an unreadable answer" to { gitHub.outcomeOf = { Outcome(0) } },
                "HTTP 403" to {
                    gitHub.outcomeOf = { if ("POST" in it) Outcome(1, errors = "HTTP 403\n") else null }
                },
            )
        changes.forEach { (reason, change) ->
            pushSandbox {
                val pull = gitHub.pull(7)
                pull.threads += thread(review("**DEFECT** x"))
                gitHub.summary(pull, summaryOf(HEAD, number = 1, defects = 1))
                change()
                val run = push(commit("x"))
                run.exitCode shouldBe 1
                run.errors shouldContain reason
                run.errors shouldContain UNKNOWN
                counted().shouldBeEmpty()
                refused.exists() shouldBe false
            }
        }
    }

    test("a damaged record refuses the push and names its comment") {
        pushSandbox {
            val body = commentOf(listOf(localReview(HEAD, defects = 0))).replace("}", "")
            val url = gitHub.comment(gitHub.pull(7)) { own(body, it) }
            push(commit("x")) shouldBe
                Run(1, "dispatch: refused to push, because the record of its reviews is damaged: $url. $STOP")
        }
    }

    test("the records on the Linear issue count if there is a key") {
        capSandbox(cap = 1) {
            linear.issues["ABC-1"] = "started"
            linear.comments += LinearComment("ABC-1", commentOf(listOf(localReview(HEAD, defects = 0))), isMine = true)
            push(commit("one")) shouldBe Run(0, "")
            environment["LINEAR_API_KEY"] = "lin_secret"
            push(commit("two")) shouldBe used(1)
        }
    }

    test("a push is refused while Linear gives no answer") {
        pushSandbox {
            environment["LINEAR_API_KEY"] = "lin_secret"
            linear.disconnected = IOException("no network")
            push(commit("x")).errors shouldContain UNKNOWN
        }
    }

    test("the hook waits while another command of the machine writes a record") {
        capSandbox(cap = 5) {
            gitHub.summary(gitHub.pull(7), summaryOf(HEAD, number = 1, defects = 0))
            val head = commit("x")
            whileLocked(git.root.resolve("d/records.lock")) { release ->
                val run = CompletableFuture.supplyAsync { push(head) }
                shouldThrow<TimeoutException> { run.get(2, TimeUnit.SECONDS) }
                release()
                run.get() shouldBe Run(0, "")
            }
        }
    }

    test("a push is refused while LOCAL_REVIEW is set") {
        pushSandbox {
            val head = commit("x")
            environment["DISPATCH_LOCAL_REVIEW"] = "1"
            push(head) shouldBe Run(1, LOCAL_REVIEW)
            push(head, "git push --dry-run") shouldBe Run(1, LOCAL_REVIEW)
            pushRefs(line(head, "refs/tags/x"), line(GONE, local = "(delete)")) shouldBe Run(0, "")
            pushRefs() shouldBe Run(0, "")
            environment["DISPATCH_LOCAL_REVIEW"] = ""
            push(head) shouldBe Run(0, "")
        }
    }

    test("a dry run and a push without a new commit ask GitHub nothing") {
        pushSandbox {
            gitHub.outcomeOf = { error("gh ran") }
            push(commit("x"), "git push --dry-run") shouldBe Run(0, "")
            pushRefs(line(GONE, local = "(delete)")) shouldBe Run(0, "")
        }
    }

    test("a review cap that is not set is 5") {
        listOf<PushSandbox.() -> Unit>(
            { environment -= "DISPATCH_REVIEW_CAP" },
            { environment["DISPATCH_REVIEW_CAP"] = "" },
        ).forEach { change ->
            pushSandbox {
                change()
                val pull = gitHub.pull(7)
                gitHub.summary(pull, summaryOf(HEAD, number = 4, defects = 0))
                push(commit("one")) shouldBe Run(0, "")
                gitHub.summary(pull, summaryOf(EARLY, number = 5, defects = 0))
                push(commit("two")) shouldBe used(5)
            }
        }
    }

    test("a review cap that is no positive number refuses the push") {
        pushSandbox {
            val head = commit("x")
            listOf("many", "0", "-1").forEach {
                environment["DISPATCH_REVIEW_CAP"] = it
                push(head) shouldBe Run(1, "dispatch: config: REVIEW_CAP must be a positive integer\n")
            }
        }
    }
})
