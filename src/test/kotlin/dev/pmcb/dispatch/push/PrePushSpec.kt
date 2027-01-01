package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.Run
import dev.pmcb.dispatch.git.BRANCH
import dev.pmcb.dispatch.github.nodes
import dev.pmcb.dispatch.github.review
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val USED = "End with DISPATCH_RESULT: parked review-cap\n"

private fun refusedBranch(name: String) =
    Run(1, "dispatch: refused to push to $name. Push to the ticket's own branch.\n")

private fun summary(number: Int) =
    nodes(review("<!-- claude-review -->\n<!-- claude-review-history: $number x -->", "issuecomment-1"))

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
            projectHook("cat >&2; echo \"hooked $1\" >&2")
            pushRefs(url = "${git.root}/missing") shouldBe Run(0, "hooked origin\n")
        }
    }

    test("a line that is not a ref refuses the push") {
        pushSandbox {
            listOf("", "HEAD", "HEAD a refs/heads/main").forEach {
                pushRefs(it) shouldBe Run(1, "dispatch: refused to push to origin: git named no ref in \"$it\"\n")
            }
        }
    }

    test("a deletion and a tag do not count and get no review") {
        pushSandbox {
            val head = reviewWith()
            pushRefs(line(GONE, local = "(delete)"), line(head, "refs/tags/x")) shouldBe Run(0, "")
            counted().shouldBeEmpty()
            reviewed.shouldBeEmpty()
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
            projectHook("echo hooked >&2")
            val one = commit("one")
            push(one) shouldBe Run(0, "hooked\n")
            push(commit("two")) shouldBe
                Run(1, "dispatch: refused to push to origin: the ticket has used its 1 pushes (CI_CAP). $USED")
            refused.readText() shouldBe "of CI_CAP=1\n"
            push(one) shouldBe Run(0, "hooked\n")
        }
    }

    test("two pushes at once cannot both use the last push") {
        pushSandbox {
            environment["DISPATCH_CI_CAP"] = "1"
            projectHook("echo other >> '$pushes'")
            push(commit("one")).errors shouldContain "the ticket has used its 1 pushes (CI_CAP)"
            counted().shouldContainExactly("other")
            refused.readText() shouldBe "of CI_CAP=1\n"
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
            environment["DISPATCH_CI_CAP"] = "many"
            push(head) shouldBe Run(1, "dispatch: config: CI_CAP must be a positive integer\n")
            environment["DISPATCH_CI_CAP"] = "1"
            environment["DISPATCH_REVIEW_CAP"] = "0"
            push(head) shouldBe Run(1, "dispatch: config: REVIEW_CAP must be a positive integer\n")
            counted().shouldBeEmpty()
        }
    }

    listOf("BASE_BRANCH", "GH_REPO", "PUSH_GUARD", "REVIEWS", "ENGINE").forEach { name ->
        test("a missing variable refuses the push: $name") {
            pushSandbox {
                val head = reviewWith()
                environment["DISPATCH_$name"] = ""
                push(head) shouldBe Run(1, "dispatch: refused to push, because DISPATCH_$name is not set\n")
                environment -= "DISPATCH_$name"
                push(head) shouldBe Run(1, "dispatch: refused to push, because DISPATCH_$name is not set\n")
            }
        }
    }

    test("the hook of the project gets the push and can refuse it") {
        pushSandbox {
            val head = reviewWith()
            projectHook("echo \"$*\"; cat; pwd; exit 3")
            push(head) shouldBe Run(3, "origin ${git.origin.folder}\n${line(head)}\n${git.folder}\n")
            counted().shouldBeEmpty()
            reviewed.shouldBeEmpty()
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

    test("a push is refused while the reviews are unknown") {
        val why = "dispatch: refused to push $BRANCH: could not read the reviews of its pull request. Push again.\n"
        pushSandbox {
            val head = commit("x")
            gitHubIsDown = true
            push(head) shouldBe Run(1, "HTTP 502\n$why")
            gitHubIsDown = false
            listed = "<html>"
            push(head).errors shouldEndWith why
            openPullRequest()
            page = "{}"
            push(head).errors shouldEndWith why
            counted().shouldBeEmpty()
        }
    }

    test("only the open pull request of the branch counts") {
        pushSandbox {
            listOf("MERGED" to false, "CLOSED" to false, "OPEN" to true).forEach { (state, fork) ->
                openPullRequest(state, fork = fork, "comments" to summary(9))
                push(commit("$state $fork")) shouldBe Run(0, "")
            }
            openPullRequest(fields = arrayOf("comments" to summary(9)))
            push(commit("open")).exitCode shouldBe 1
        }
    }

    test("REVIEW_CAP counts the reviews of the CI and the local ones") {
        pushSandbox {
            openPullRequest(fields = arrayOf("comments" to summary(3)))
            push(commit("one")) shouldBe Run(0, "")
            record("a")
            record("a")
            record("b", defect(), """"old":true""")
            push(commit("two")) shouldBe Run(0, "")
            record("c")
            val why = "all 5 reviews are used (REVIEW_CAP)"
            push(commit("three")) shouldBe Run(1, "dispatch: refused to push, because $why. $USED")
            refused.readText() shouldBe "$why\n"
            counted().size shouldBe 2
        }
    }

    test("a damaged record of the local reviews refuses the push") {
        pushSandbox {
            val head = commit("x")
            listOf("{", "null", "[]", "{}").forEach {
                records.writeText("$it\n")
                push(head) shouldBe
                    Run(1, "dispatch: refused to push, because the record of the reviews is damaged: $records. $USED")
            }
        }
    }

    test("a file of the guard that cannot be written refuses the push") {
        pushSandbox {
            val head = commit("x")
            environment["DISPATCH_PUSH_GUARD"] = "${git.root}/missing"
            val run = push(head)
            run.exitCode shouldBe 1
            run.errors shouldContain "dispatch: refused to push, because of a file error: "
            commands.shouldNotBeEmpty()
        }
    }
})
