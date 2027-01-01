package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.Run
import dev.pmcb.dispatch.git.BRANCH
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val USED = "End with DISPATCH_RESULT: parked review-cap\n"

private fun refusedBranch(name: String) =
    Run(1, "dispatch: refused to push to $name. Push to the ticket's own branch.\n")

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
            pushRefs(line(head, "refs/heads/$BRANCH/main"), line(head, "refs/tags/main")) shouldBe Run(0, "")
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

    listOf("BASE_BRANCH", "PUSH_GUARD", "GH_REPO").forEach { name ->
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

    test("a repository that is not owner/name refuses the push") {
        pushSandbox {
            val head = commit("x")
            listOf("example-repo", "/example-repo", "example-owner/", "github.com/a/b", "a b/c", "a/b\n").forEach {
                environment["DISPATCH_GH_REPO"] = it
                withClue(it) { push(head) shouldBe Run(1, "dispatch: config: GH_REPO must be owner/name\n") }
            }
            environment["DISPATCH_GH_REPO"] = "A-b_c/d.e_f-1"
            push(head) shouldBe Run(0, "")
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
            guard.deleteExisting()
            val run = push(head)
            run.exitCode shouldBe 1
            run.errors shouldContain "dispatch: refused to push, because of a file error: "
        }
    }
})
