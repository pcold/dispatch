package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.Run
import dev.pmcb.dispatch.git.BRANCH
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.state.ReviewReset
import dev.pmcb.dispatch.state.ciReview
import dev.pmcb.dispatch.state.localReview
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val USED = "End with DISPATCH_RESULT: parked review-cap\n"

private fun refusedBranch(name: String) =
    Run(1, "dispatch: refused to push to $name. Push to the ticket's own branch.\n")

private fun used(cap: Int, end: String = "") =
    Run(1, "dispatch: refused to push, because all $cap reviews are used (REVIEW_CAP)$end. $USED")

class PrePushSpec : FunSpec({
    test("a push to the base branch is refused in every form") {
        pushSandbox {
            val head = commit("a message")
            val main = "refs/heads/main"
            listOf(
                listOf(line(head, main)),
                listOf(line(GONE, main, "(delete)")),
                listOf(line(head), line(head, main)),
                listOf(line(head, main, "HEAD^{/a message}")),
            ).forEach { pushRefs(*it.toTypedArray()) shouldBe refusedBranch("main") }
            counted().shouldBeEmpty()
        }
    }

    test("another ref that is named like the base branch is pushed") {
        pushSandbox {
            val head = commit("x")
            pushRefs(line(head, "refs/heads/feature/main"), line(head, "refs/tags/main")) shouldBe Run(0, "")
        }
    }

    test("a push without refs only runs the hook of the project") {
        pushSandbox {
            projectHook("cat; echo \"hooked $1\"")
            pushRefs(url = "${git.root}/missing") shouldBe Run(0, "")
            hooked() shouldBe "hooked origin\n"
        }
    }

    test("a line that is not a ref refuses the push") {
        pushSandbox {
            listOf("", "HEAD", "HEAD a refs/heads/main").forEach {
                pushRefs(it) shouldBe Run(1, "dispatch: refused to push to origin: git named no ref in \"$it\"\n")
            }
        }
    }

    test("a deletion and a tag do not count") {
        pushSandbox {
            pushRefs(line(GONE, local = "(delete)"), line(commit("x"), "refs/tags/x")) shouldBe Run(0, "")
            counted().shouldBeEmpty()
        }
    }

    test("the default branch of the remote is refused too") {
        pushSandbox {
            environment["DISPATCH_BASE_BRANCH"] = "develop"
            val head = commit("x")
            listOf("develop", "main").forEach { pushRefs(line(head, "refs/heads/$it")) shouldBe refusedBranch(it) }
        }
    }

    test("a push is refused while the default branch is unknown") {
        pushSandbox {
            val run = pushRefs(line(commit("x")), url = "${git.root}/missing")
            run.exitCode shouldBe 1
            run.errors shouldEndWith "dispatch: refused to push to origin: could not read its default branch\n"
        }
    }

    test("a remote without a default branch gets its first push") {
        pushSandbox {
            git.repository.gitIn(git.root, "init", "-q", "--bare", "empty")
            pushRefs(line(commit("x")), url = "${git.root}/empty") shouldBe Run(0, "")
        }
    }

    test("a dry run does not count") {
        pushSandbox {
            environment["DISPATCH_CI_CAP"] = "1"
            push(commit("one")) shouldBe Run(0, "")
            val head = commit("two")
            listOf("--dry-run", "--dry", "-n", "-fn", "-nf origin HEAD").forEach {
                push(head, "git push $it") shouldBe Run(0, "")
            }
            counted().size shouldBe 1
        }
    }

    test("a push that only looks like a dry run counts") {
        pushSandbox {
            listOf("", "git push origin a-n", "git push --no-verify", "git push -f", "git push x--dry-run").forEach {
                val head = commit("of $it")
                push(head, it) shouldBe Run(0, "")
                counted().last() shouldBe head
            }
        }
    }

    test("each new head counts once") {
        pushSandbox {
            val one = commit("one")
            push(one)
            push(one)
            pushes.writeText("\n$one\n\n")
            environment["DISPATCH_CI_CAP"] = "2"
            val two = commit("two")
            push(two) shouldBe Run(0, "")
            counted().filter { it.isNotEmpty() }.shouldContainExactly(one, two)
        }
    }

    test("a new head after CI_CAP is refused") {
        pushSandbox {
            environment["DISPATCH_CI_CAP"] = "1"
            projectHook("echo hooked")
            val one = commit("one")
            push(one) shouldBe Run(0, "")
            push(commit("two")) shouldBe
                Run(1, "dispatch: refused to push to origin: the ticket has used its 1 pushes (CI_CAP). $USED")
            refused.readText() shouldBe "of CI_CAP=1\n"
            push(one) shouldBe Run(0, "")
            hooked() shouldBe "hooked\nhooked\n"
        }
    }

    test("a cap that is not set has its default") {
        listOf<PushSandbox.() -> Unit>(
            { environment["DISPATCH_CI_CAP"] = "" },
            { environment -= "DISPATCH_CI_CAP" },
        ).forEach { change ->
            pushSandbox {
                change()
                pushes.writeText("x\n".repeat(9))
                push(commit("one")) shouldBe Run(0, "")
                push(commit("two")).errors shouldContain "the ticket has used its 10 pushes (CI_CAP)"
            }
        }
    }

    test("a cap that is no number refuses the push") {
        pushSandbox {
            val head = commit("x")
            listOf("many", "0", "-1").forEach {
                environment["DISPATCH_CI_CAP"] = it
                push(head) shouldBe Run(1, "dispatch: config: CI_CAP must be a positive integer\n")
            }
            counted().shouldBeEmpty()
        }
    }

    listOf("BASE_BRANCH", "PUSH_GUARD").forEach { name ->
        test("a missing variable refuses the push: $name") {
            pushSandbox {
                val head = commit("x")
                environment["DISPATCH_$name"] = ""
                push(head) shouldBe Run(1, "dispatch: refused to push, because DISPATCH_$name is not set\n")
                environment -= "DISPATCH_$name"
                push(head) shouldBe Run(1, "dispatch: refused to push, because DISPATCH_$name is not set\n")
            }
        }
    }

    test("the hook of the project gets the push and can refuse it") {
        pushSandbox {
            val head = commit("x")
            projectHook("echo \"$*\"; cat; pwd; exit 3")
            push(head) shouldBe Run(3, "")
            hooked() shouldBe "origin ${git.origin.folder}\n${line(head)}\n${git.folder}\n"
            counted().shouldBeEmpty()
        }
    }

    test("a hook of the project that cannot start refuses the push and says why") {
        pushSandbox {
            projectHook("exit 0")
            projectHook.writeText("#!/missing/interpreter\n")
            val run = push(commit("x"))
            run.exitCode shouldBe 127
            run.errors shouldContain "$projectHook"
            counted().shouldBeEmpty()
        }
    }

    test("a hook of the project that git would not run is skipped") {
        pushSandbox {
            projectHook.exists() shouldBe false
            push(commit("one")) shouldBe Run(0, "")
            projectHook("exit 1", mode = "rw-------")
            push(commit("two")) shouldBe Run(0, "")
        }
    }

    test("a file of the guard that cannot be written refuses the push") {
        pushSandbox {
            val head = commit("x")
            environment["DISPATCH_PUSH_GUARD"] = "${git.root}/missing/ABC-1"
            val run = push(head)
            run.exitCode shouldBe 1
            run.errors shouldContain "dispatch: refused to push, because of a file error: "
        }
    }

    test("REVIEW_CAP counts the reviews of the CI and the local ones") {
        val local = List(3) { localReview("$it", defects = 0) }
        listOf<Pair<Boolean, PushSandbox.() -> Unit>>(
            true to { openPullRequest() },
            true to { openPullRequest(ciReviews(2)) },
            false to { openPullRequest(ciReviews(3)) },
            false to {
                openPullRequest(ciReviews(1))
                record(local[0], local[1], local[1])
            },
            true to {
                openPullRequest(ciReviews(1))
                record(local[0], local[0])
            },
            true to {
                openPullRequest(ciReviews(4))
                record(*local.toTypedArray(), ciReview(7, 3, HEAD, defects = 1), ReviewReset(HEAD), local[0])
            },
        ).forEachIndexed { index, (passes, prepare) ->
            withClue(index) {
                pushSandbox {
                    environment["DISPATCH_REVIEW_CAP"] = "3"
                    prepare()
                    val head = commit("x")
                    push(head) shouldBe if (passes) Run(0, "") else used(3)
                    refused.exists() shouldBe !passes
                    if (!passes) refused.readText() shouldBe "all 3 reviews are used (REVIEW_CAP)\n"
                    push(head, "git push --dry-run") shouldBe Run(0, "")
                }
            }
        }
    }

    test("a merged pull request and one of a fork do not count") {
        pushSandbox {
            environment["DISPATCH_REVIEW_CAP"] = "1"
            openPullRequest(ciReviews(1), number = 9, fork = true)
            openPullRequest(ciReviews(1), number = 8, state = "MERGED")
            listOf(8, 9).forEach { record(localReview(HEAD, defects = 0), number = it) }
            openPullRequest(number = 6, state = "CLOSED")
            push(commit("one")) shouldBe Run(0, "")
            record(localReview(HEAD, defects = 1), number = 6)
            push(commit("two")) shouldBe used(1, ", and the last one found a DEFECT")
        }
    }

    test("the reviews of a closed pull request count with those of the next one") {
        pushSandbox {
            environment["DISPATCH_REVIEW_CAP"] = "5"
            openPullRequest(ciReviews(4), number = 6, state = "CLOSED")
            push(commit("one")) shouldBe Run(0, "")
            openPullRequest(ciReviews(1))
            push(commit("two")) shouldBe used(5)
        }
    }

    test("a push to another branch does not escape the review cap") {
        val records = Array(2) { localReview("$it", defects = 0) }
        listOf<PushSandbox.() -> Unit>(
            { record(*records) },
            {
                record(records[0])
                openPullRequest(ciReviews(1), number = 8, branch = "other")
            },
        ).forEach { prepare ->
            pushSandbox {
                environment["DISPATCH_REVIEW_CAP"] = "2"
                openPullRequest()
                prepare()
                pushRefs(line(commit("x"), "refs/heads/other")) shouldBe used(2)
            }
        }
    }

    test("the reviews of the CI on another branch count from the first push to it") {
        listOf(true, false).forEach { hasPullRequest ->
            withClue(hasPullRequest) {
                pushSandbox {
                    environment["DISPATCH_REVIEW_CAP"] = "5"
                    if (hasPullRequest) openPullRequest(ciReviews(1))
                    val one = commit("one")
                    push(one) shouldBe Run(0, "")
                    pushRefs(line(one, "refs/heads/other")) shouldBe Run(0, "")
                    openPullRequest(ciReviews(1))
                    push(commit("two")) shouldBe Run(0, "")
                    openPullRequest(ciReviews(4), number = 8, branch = "other")
                    push(commit("three")) shouldBe used(5)
                    record(ReviewReset(HEAD))
                    recorded().pushedBranches shouldBe setOf("other")
                }
            }
        }
    }

    test("a push is refused while git cannot list the branches") {
        pushSandbox {
            val head = commit("x")
            branchesAnswer = Outcome(128, errors = "fatal: x\n")
            push(head) shouldBe Run(1, "dispatch: refused to push to origin: git listed no branches: fatal: x\n")
        }
    }

    test("a clone without a branch of the ticket refuses the push") {
        pushSandbox {
            val head = commit("x")
            git.repository.git("branch", "-m", BRANCH, "dispatch/abc-12-other")
            push(head) shouldBe Run(1, "dispatch: refused to push to origin: the clone has no branch of ABC-1\n")
        }
    }

    test("a push is refused while the reviews are unknown") {
        mapOf(Outcome(1, errors = "HTTP 502\n") to "HTTP 502\n", Outcome(0, "x") to "gh printed an unreadable answer")
            .forEach { (answer, reason) ->
                pushSandbox {
                    gitHubAnswer = answer
                    val run = push(commit("x"))
                    run.exitCode shouldBe 1
                    run.errors shouldContain reason
                    run.errors shouldEndWith
                        "dispatch: refused to push to origin: could not read the reviews of its pull request. Push again.\n"
                    counted().shouldBeEmpty()
                }
            }
    }

    test("a damaged record of the reviews refuses the push") {
        listOf<PushSandbox.() -> Unit>(
            { waiting.writeText("x\n") },
            {
                record(localReview(HEAD, defects = 0))
                comments.getValue(7)[0] += "\nx"
            },
        ).forEach { damage ->
            pushSandbox {
                openPullRequest()
                damage()
                val run = push(commit("x"))
                run.exitCode shouldBe 1
                run.errors shouldContain "dispatch: refused to push, because the record of the reviews is damaged: "
                run.errors shouldEndWith USED
            }
        }
    }

    test("a review cap that is not set has its default") {
        listOf<PushSandbox.() -> Unit>({ environment["DISPATCH_REVIEW_CAP"] = "" }, {}).forEach { change ->
            pushSandbox {
                change()
                openPullRequest(ciReviews(4))
                push(commit("one")) shouldBe Run(0, "")
                openPullRequest(ciReviews(5))
                push(commit("two")) shouldBe used(5)
            }
        }
    }

    test("a review cap that is no number refuses the push") {
        pushSandbox {
            val head = commit("x")
            listOf("many", "0").forEach {
                environment["DISPATCH_REVIEW_CAP"] = it
                push(head) shouldBe Run(1, "dispatch: config: REVIEW_CAP must be a positive integer\n")
            }
        }
    }

    test("a missing variable of the reviews refuses the push") {
        listOf("DISPATCH_GH_REPO", "DISPATCH_ENGINE").forEach { name ->
            pushSandbox {
                val head = reviewWith()
                environment[name] = ""
                push(head) shouldBe Run(1, "dispatch: refused to push, because $name is not set\n")
                environment -= name
                push(head) shouldBe Run(1, "dispatch: refused to push, because $name is not set\n")
                reviewed.shouldBeEmpty()
            }
        }
    }
})
