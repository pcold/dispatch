package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.command.eventually
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.Outcome
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldStartWith
import kotlin.concurrent.thread
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val RESTART = "dispatch: the engine was updated while it ran. Restart the dispatcher.\n"
private const val USAGE = "usage: self-review.sh [interrogate]\n"
private const val UNCHANGED = "the diff has not changed since the first one"
private const val TWO = "there were two before this push already"
private const val NOT_RISKY = "the diff is not high-risk, because it changes nothing in HIGH_RISK_PATHS"
private const val NOTHING_BLOCKS = "the first one before this push found nothing that blocks"
private const val EVERY_PUSH = "every push runs the local review already"
private const val JOB_ENDED = "dispatch: stopped the self-review, because the job has ended\n"
private const val LEAVES_PROCESSES = "sleep 60 & echo \$! > pid; echo 'SELF_REVIEW: clean'; wait"

private val prompt =
    """
    Review the whole diff "git diff origin/main...HEAD" of this repository, as its CI review does. Follow docs/rules.md if that
    file exists. Read the code around a line before you report it. Do not change the branch or its files, and never push.

    Start each finding with its place and its severity, such as "src/a.sh:12 **DEFECT**". These severities block:
    DEFECT, NEEDS JUSTIFICATION. A preference that no rule covers is a **NIT**, which does not block.

    End your final message with one line, exactly one of:
    SELF_REVIEW: blocking
    SELF_REVIEW: clean
    Use blocking if at least one finding has a severity that blocks. Use clean if there are only NITs or no findings.

    """.trimIndent()

private fun isGone(pid: String) = ProcessHandle.of(pid.toLong()).map { !it.isAlive }.orElse(true)

private fun SelfReviewSandbox.failure(vararg arguments: String): String {
    val outcome = review(*arguments)
    outcome.exitCode shouldBe 1
    recorded shouldBe emptyList()
    return outcome.errors.removePrefix("dispatch: the self-review failed: ").removeSuffix("\n")
}

class SelfReviewSpec : FunSpec({
    test("the first self-review always runs") {
        selfReviewSandbox {
            pushed("")
            finds("clean")

            review() shouldBe Outcome(0, "a.sh:1 It is wrong.\n\nSELF_REVIEW: clean\n")

            val review = reviews.single()
            review.words shouldBe listOf("claude", "-p", "--model", "opus", "--permission-mode", "default")
            review.input shouldBe prompt
            review.timeout shouldBe 25.minutes
            review.directory shouldBe git.folder
            log shouldBe listOf("2027-01-01T10:00:00Z ABC-1: self-review 1 before this push (review)")
            recorded.single() shouldStartWith "none "
            recorded.single() shouldEndWith " clean"
        }
    }

    test("the next push gets a first self-review again") {
        selfReviewSandbox {
            finds("clean")
            review().succeeded shouldBe true
            pushed("abc\ndef\n")
            review().succeeded shouldBe true
            refusal() shouldBe NOTHING_BLOCKS
            recorded.map { it.substringBefore(' ') } shouldBe listOf("none", "def")
        }
    }

    test("a second self-review needs a blocking finding and a changed diff") {
        selfReviewSandbox {
            finds("blocking")
            review().succeeded shouldBe true
            refusal() shouldBe UNCHANGED
            git.inWorktree("commit", "-q", "--allow-empty", "-m", "no change of the diff")
            refusal() shouldBe UNCHANGED
            change("a.sh")
            finds("clean")
            review().succeeded shouldBe true
            change("a.sh")
            refusal() shouldBe TWO
            log shouldContain "2027-01-01T10:00:00Z ABC-1: self-review 2 before this push (review)"
        }
    }

    test("a third self-review is refused after two that block") {
        selfReviewSandbox {
            change("risky")
            finds("blocking")
            review("interrogate").succeeded shouldBe true
            change("a.sh")
            review().succeeded shouldBe true
            change("a.sh")
            refusal() shouldBe TWO
            refusal("interrogate") shouldBe TWO
        }
    }

    test("nits start no second self-review") {
        selfReviewSandbox {
            finds("clean")
            review().succeeded shouldBe true
            change("a.sh")
            refusal() shouldBe NOTHING_BLOCKS
        }
    }

    test("interrogate needs a high-risk diff") {
        selfReviewSandbox {
            listOf("x", "src/risky", "risky.sh", "src/author/login.sh").forEach(::change)
            finds("blocking")
            refusal("interrogate") shouldBe NOT_RISKY

            change("src/auth/login.sh")
            review("interrogate").succeeded shouldBe true

            reviews.single().input shouldBe "/interrogate\n$prompt"
            reviews.single().words.takeLast(2) shouldBe listOf("--permission-mode", "bypassPermissions")
            refusal() shouldBe UNCHANGED
            change("a.sh")
            review().succeeded shouldBe true
            change("a.sh")
            refusal() shouldBe TWO
        }
    }

    test("interrogate is refused without high-risk paths") {
        selfReviewSandbox {
            change("src/auth/login.sh")
            listOf("", "  ").forEach {
                environment["DISPATCH_HIGH_RISK_PATHS"] = it
                refusal("interrogate") shouldBe NOT_RISKY
            }
        }
    }

    mapOf<String, SelfReviewSandbox.() -> Unit>(
        "a file in the folder" to { change("x/a") },
        "a nested file" to { change("x/y/z/a b") },
        "a deleted file" to { git.inWorktree("rm", "-q", "shared") },
        "a renamed file" to { git.inWorktree("mv", "shared", "moved") },
    ).forEach { (name, action) ->
        test("interrogate runs for each form of a high-risk diff: $name") {
            selfReviewSandbox {
                environment["DISPATCH_HIGH_RISK_PATHS"] = " no/** \n\tx/**  shared\n"
                action()
                git.inWorktree("commit", "-q", "--allow-empty", "-m", "work")
                finds("clean")
                review("interrogate").succeeded shouldBe true
            }
        }
    }

    test("a build in a self-review uses the lock of the project") {
        selfReviewSandbox {
            environment["BUILD_LOCK"] = "/tmp/project.lock"
            runs("echo \"built under \$BUILD_LOCK\"; echo 'SELF_REVIEW: clean'")
            review().output shouldBe "built under /tmp/project.lock\nSELF_REVIEW: clean\n"
        }
    }

    test("no billing variable reaches a self-review") {
        selfReviewSandbox {
            environment["ANTHROPIC_API_KEY"] = "billing"
            environment["CLAUDE_CODE_USE_NEW_CLOUD"] = "billing"
            runs("env; echo 'SELF_REVIEW: clean'")
            val seen = review().output.lines()
            seen.filter { it.endsWith("=billing") } shouldBe emptyList()
            seen shouldContain "DISPATCH_BASE_BRANCH=main"
        }
    }

    test("the prompt names the labels that block") {
        selfReviewSandbox {
            finds("blocking")
            mapOf(null to "none", "" to "none", "P1" to "P1", "P1,P 2" to "P1, P 2").forEach { (labels, text) ->
                if (labels != null) environment["DISPATCH_BLOCKING_LABELS"] = labels
                if (labels == null) environment -= "DISPATCH_BLOCKING_LABELS"
                record("")
                review().succeeded shouldBe true
                reviews.last().input shouldContain "These severities block:\n$text. A preference"
            }
        }
    }

    test("a failed self-review does not count") {
        selfReviewSandbox {
            claude = { Outcome(1, "half", "no login\n") }
            failure() shouldBe "no login\ndispatch: the self-review failed: claude ended with exit code 1"
            log.last() shouldEndWith " ABC-1: a self-review (review) failed: claude ended with exit code 1"
            claude = { Outcome(127) }
            failure() shouldBe "claude ended with exit code 127"
            finds("blocking")
            review().succeeded shouldBe true
            recorded.size shouldBe 1
        }
    }

    listOf(
        "",
        "I could not finish.",
        "SELF_REVIEW:",
        "SELF_REVIEW: blocked",
        "SELF_REVIEW: BLOCKING",
        "  SELF_REVIEW: clean",
        "I end with SELF_REVIEW: clean",
        "SELF_REVIEW: clean\nSELF_REVIEW: unsure",
    ).forEach { text ->
        test("a self-review without a result does not count: ${text.replace("\n", " then ")}") {
            selfReviewSandbox {
                claude = { Outcome(0, "$text\n") }
                review() shouldBe Outcome(1, "$text\n", "dispatch: the self-review failed: it reported no result\n")
                recorded shouldBe emptyList()
            }
        }
    }

    mapOf(
        "**SELF_REVIEW: blocking**" to "blocking",
        "`SELF_REVIEW: clean`" to "clean",
        "SELF_REVIEW:clean" to "clean",
        "SELF_REVIEW: blocking (2 findings)" to "blocking",
        "SELF_REVIEW: clean\r\n" to "clean",
        "SELF_REVIEW: clean\nmore\nSELF_REVIEW: blocking\n\nbye" to "blocking",
    ).forEach { (text, result) ->
        test("each form of the result line counts: ${text.replace(Regex("\\s+"), " ")}") {
            selfReviewSandbox {
                claude = { Outcome(0, text) }
                review().succeeded shouldBe true
                recorded.single().substringAfterLast(' ') shouldBe result
            }
        }
    }

    test("a self-review without a reviewable diff fails") {
        selfReviewSandbox {
            git.write("a.sh", "not committed")
            failure() shouldBe "commit your changes first"
            git.inWorktree("checkout", "-q", "a.sh")
            environment["DISPATCH_BASE_BRANCH"] = "gone"
            failure() shouldStartWith "git diff failed: "
            environment["DISPATCH_BASE_BRANCH"] = "main"
            directory = git.root
            failure() shouldBe "not in the worktree"
            directory = git.folder
            git.inWorktree("reset", "-q", "--hard", "origin/main")
            failure() shouldBe "there is no diff"
            reviews.size shouldBe 0
        }
    }

    test("an untracked file or a subfolder does not stop a self-review") {
        selfReviewSandbox {
            change("risky")
            git.write("sub/untracked", "text")
            directory = git.folder.resolve("sub")
            finds("clean")
            review("interrogate").succeeded shouldBe true
            reviews.single().directory shouldBe git.folder
        }
    }

    test("a change of bytes that are not text is a changed diff") {
        selfReviewSandbox {
            finds("blocking")
            listOf(0xE9, 0xE8).forEach {
                git.folder.resolve("latin").writeBytes(byteArrayOf(it.toByte(), '\n'.code.toByte()))
                git.inWorktree("add", "latin")
                git.inWorktree("commit", "-q", "-m", "work")
                review().succeeded shouldBe true
            }
        }
    }

    test("a damaged record never allows more reviews") {
        selfReviewSandbox {
            val results = listOf("block", "blocking clean", "blocking\r", "blocking\u00a0", "blocking.", "BLOCKING", "")
            val others = listOf("none", "none abc", "none blocking\n", "\nother abc blocking\nnone abc clean")
            val lines = others + results.map { result -> "none abc $result\n" }
            lines.forEach {
                record(it)
                refusal() shouldBe NOTHING_BLOCKS
            }
            record("none abc\nnone")
            refusal() shouldBe TWO
            record(" none abc blocking\n\tnone\tabd  blocking\n")
            refusal() shouldBe TWO
        }
    }

    test("only a whole blocking record allows a second self-review") {
        listOf("none abc blocking\n", "none abc blocking", " none\tabc  blocking \n").forEach {
            selfReviewSandbox {
                record(it)
                finds("clean")
                review().succeeded shouldBe true
                refusal() shouldBe TWO
            }
        }
    }

    test("a record after a line without its end counts") {
        selfReviewSandbox {
            record("old abc clean")
            pushed("old\nnew \n")
            finds("blocking")
            review().succeeded shouldBe true
            refusal() shouldBe UNCHANGED
            change("a.sh")
            review().succeeded shouldBe true
            change("a.sh")
            refusal() shouldBe TWO
            recorded.map { it.substringBefore(' ') } shouldBe listOf("old", "new", "new")
        }
    }

    test("a self-review ends with all its processes at the time limit") {
        selfReviewSandbox {
            runs(LEAVES_PROCESSES)
            val outcome = review(limit = 2.seconds)
            outcome shouldBe Outcome(1, "", "dispatch: the self-review failed: claude ended with exit code 124\n")
            recorded shouldBe emptyList()
            val pid = git.folder.resolve("pid").readText().trim()
            eventually { isGone(pid) }
        }
    }

    test("a self-review needs each setting of the engine") {
        selfReviewSandbox {
            val all = environment.toMap()
            val needed = listOf("DISPATCH_REVIEW_CONTRACT", "DISPATCH_BASE_BRANCH", "DISPATCH_PERMISSION_MODE")
            val incomplete =
                needed.map { all + (it to "") } + (needed + "DISPATCH_HIGH_RISK_PATHS").map { all - it }
            incomplete.forEach {
                environment.clear()
                environment += it
                review() shouldBe Outcome(1, errors = RESTART)
            }
            log shouldBe emptyList()
        }
    }

    test("a self-review without the push guard is refused") {
        selfReviewSandbox {
            val expected = Outcome(1, errors = "dispatch: self-review.sh runs only in a dispatched session\n")
            environment["DISPATCH_PUSH_GUARD"] = ""
            review() shouldBe expected
            environment -= "DISPATCH_PUSH_GUARD"
            review() shouldBe expected
        }
    }

    @OptIn(ExperimentalPathApi::class)
    test("a deleted push guard fails the self-review") {
        selfReviewSandbox {
            guard.deleteRecursively()
            failure() shouldContain "self-review.lock"
            reviews.size shouldBe 0
        }
    }

    test("each plain argument starts a plain review") {
        selfReviewSandbox {
            finds("blocking")
            listOf(emptyArray(), arrayOf(""), arrayOf("review")).forEach {
                record("")
                review(*it).succeeded shouldBe true
            }
            log.map { it.substringAfterLast(' ') }.distinct() shouldContainExactly listOf("(review)")
        }
    }

    test("an unknown argument prints the usage") {
        selfReviewSandbox {
            listOf("Interrogate", "--help", "interrogate now").forEach {
                review(it) shouldBe Outcome(1, errors = USAGE)
            }
        }
    }

    test("two self-reviews at once are not both the first") {
        selfReviewSandbox {
            claude = {
                installed(limit = 4.seconds).exitCode shouldBe null
                Outcome(0, "SELF_REVIEW: clean")
            }
            review().succeeded shouldBe true
            installed() shouldBe Outcome(3, errors = "dispatch: refused a self-review: $NOTHING_BLOCKS\n")
            recorded.size shouldBe 1
        }
    }

    test("the local review turns both kinds of self-review off") {
        selfReviewSandbox {
            change("risky")
            environment["DISPATCH_LOCAL_REVIEW"] = "review.yml"
            refusal() shouldBe EVERY_PUSH
            refusal("interrogate") shouldBe EVERY_PUSH
        }
    }

    test("the installed script refuses like the class") {
        selfReviewSandbox {
            val refused = Outcome(3, errors = "dispatch: refused a self-review: $NOT_RISKY\n")
            installed("interrogate") shouldBe refused
            installed("interrogate", changes = mapOf("DISPATCH_JOB_PID" to "")) shouldBe refused
            installed("one two") shouldBe Outcome(1, errors = USAGE)
            installed(changes = mapOf("DISPATCH_REVIEW_CONTRACT" to "")) shouldBe Outcome(1, errors = RESTART)
        }
    }

    test("a self-review does not start after its job") {
        selfReviewSandbox {
            listOf("999999999", "abc").forEach {
                installed(changes = mapOf("DISPATCH_JOB_PID" to it)) shouldBe Outcome(1, errors = JOB_ENDED)
            }
            log shouldBe emptyList()
        }
    }

    test("a self-review ends with its job") {
        selfReviewSandbox {
            val late = "trap \"sleep 60 & echo \\$! > '${git.root}/late-pid'; wait\" TERM"
            val slow = script("slow", "$late\necho \$\$ > '${git.root}/git-pid'\nsleep 60 & wait\nexit 1")
            git.inWorktree("config", "core.fsmonitor", "$slow")
            val script = "echo \$\$ > '${git.root}/job-pid'; until [ -s '${git.root}/git-pid' ]; do sleep 0.1; done"
            val job = thread { git.repository.runner.run(Command(listOf("sh", "-c", script))) }
            eventually { textOf("job-pid").isNotEmpty() }

            val outcome = installed(changes = mapOf("DISPATCH_JOB_PID" to textOf("job-pid")), limit = 50.seconds)

            outcome.exitCode shouldBe 1
            outcome.errors shouldStartWith JOB_ENDED
            listOf("git-pid", "late-pid").map { isGone(textOf(it)) } shouldBe listOf(true, true)
            job.join()
        }
    }
})
