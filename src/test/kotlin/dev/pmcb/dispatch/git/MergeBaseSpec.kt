package dev.pmcb.dispatch.git

import dev.pmcb.dispatch.Setting
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.readText

@OptIn(ExperimentalPathApi::class)
class MergeBaseSpec : FunSpec({
    fun GitSandbox.waitsUnchanged(): String {
        val before = listOf(inWorktree("rev-parse", "HEAD"), inWorktree("status", "--porcelain", "--ignored"))
        val message = merge().shouldBeInstanceOf<TicketWaits>().message
        listOf(inWorktree("rev-parse", "HEAD"), inWorktree("status", "--porcelain", "--ignored")) shouldBe before
        return message
    }

    test("the base branch is merged with a merge commit") {
        gitSandbox {
            prepare()
            val work = commit("a", "1")
            val main = commitToMain("shared", "new\n")

            merge() shouldBe Ready(BRANCH, folder)

            inWorktree("rev-parse", "HEAD^1", "HEAD^2") shouldBe "$work\n$main"
            inWorktree("branch", "--show-current") shouldBe BRANCH
            inWorktree("status", "--porcelain") shouldBe ""
            folder.resolve("shared").readText() shouldBe "new\n"
        }
    }

    test("a branch without own commits moves to the base branch") {
        gitSandbox {
            prepare()
            val main = commitToMain("shared", "new\n")

            merge() shouldBe Ready(BRANCH, folder)

            inWorktree("rev-parse", "HEAD") shouldBe main
        }
    }

    test("a branch that has the whole base branch stays as it is") {
        gitSandbox {
            prepare()
            val work = commit("a", "1")

            merge() shouldBe Ready(BRANCH, folder)

            inWorktree("rev-parse", "HEAD") shouldBe work
        }
    }

    test("a conflict names its files and changes nothing") {
        gitSandbox {
            prepare()
            commit("new\nfile", "mine")
            val work = commit("shared", "mine\n")
            commitToMain("new\nfile", "theirs")
            commitToMain("shared", "theirs\n")

            merge() shouldBe Conflict(listOf("new\nfile", "shared"))

            inWorktree("rev-parse", "HEAD") shouldBe work
            inWorktree("status", "--porcelain") shouldBe ""
        }
    }

    listOf(
        Triple("an untracked file", "notes", "notes"),
        Triple("an ignored file", "build.log", "build.log"),
        Triple("a folder of ignored files", "out/build.log", "out"),
        Triple("an ignored file where the base branch has a folder", "out.log", "out.log/file"),
    ).forEach { (name, mine, theirs) ->
        listOf(true, false).forEach { hasWork ->
            test("a merge does not overwrite $name, own commits: $hasWork") {
                gitSandbox {
                    prepare()
                    if (hasWork) commit("a", "1")
                    write(mine, "mine")
                    commitToMain(theirs, "theirs")

                    waitsUnchanged()

                    folder.resolve(mine).readText() shouldBe "mine"
                }
            }
        }
    }

    test("a merge does not overwrite an uncommitted change even if the host stashes") {
        gitSandbox {
            prepare()
            commit("a", "1")
            write("shared", "mine")
            commitToMain("shared", "theirs")
            repository.git("config", "merge.autoStash", "true")

            waitsUnchanged() shouldContain "shared"

            folder.resolve("shared").readText() shouldBe "mine"
        }
    }

    test("a merge keeps an uncommitted change of another file") {
        gitSandbox {
            prepare()
            commit("a", "1")
            write("a", "unsaved")
            commitToMain("shared", "new\n")

            merge() shouldBe Ready(BRANCH, folder)

            folder.resolve("a").readText() shouldBe "unsaved"
        }
    }

    test("a merge waits while an earlier one is not committed") {
        gitSandbox {
            prepare()
            commit("a", "1")
            val main = commitToMain("shared", "new\n")
            repository.git("fetch", "-q", "origin")
            inWorktree("merge", "-q", "--no-commit", "origin/main")

            waitsUnchanged() shouldContain "MERGE_HEAD"

            inWorktree("rev-parse", "MERGE_HEAD") shouldBe main
        }
    }

    test("a merge has the base branch that it read even if a fetch moves it meanwhile") {
        gitSandbox {
            prepare()
            val work = commit("a", "1")
            val main = commitToMain("shared", "new\n")
            beforeCommand = { words ->
                if ("commit-tree" in words) {
                    commitToMain("late", "late")
                    repository.git("fetch", "-q", "origin")
                }
            }

            merge() shouldBe Ready(BRANCH, folder)

            inWorktree("rev-parse", "HEAD^1", "HEAD^2") shouldBe "$work\n$main"
            beforeCommand = {}
            merge() shouldBe Ready(BRANCH, folder)
            folder.resolve("late").readText() shouldBe "late"
        }
    }

    listOf(true, false).forEach { hasWork ->
        test("a merge waits if the branch gets a commit meanwhile, own commits: $hasWork") {
            gitSandbox {
                prepare()
                if (hasWork) commit("a", "1")
                commitToMain("shared", "new\n")
                var late = ""
                beforeCommand = { words -> if ("--ff-only" in words) late = commit("late", "late") }

                merge().shouldBeInstanceOf<TicketWaits>()

                inWorktree("rev-parse", "HEAD") shouldBe late
            }
        }
    }

    test("a merge waits if the branch gets a commit while the merge commit is made") {
        gitSandbox {
            prepare()
            commit("a", "1")
            commitToMain("shared", "new\n")
            var late = ""
            beforeCommand = { words -> if ("commit-tree" in words) late = commit("late", "late") }

            merge().shouldBeInstanceOf<TicketWaits>()

            inWorktree("rev-parse", "HEAD") shouldBe late
        }
    }

    listOf(listOf("--detach"), listOf("-b", "other")).forEach { options ->
        test("a merge waits if the worktree is not on the branch of the ticket: $options") {
            gitSandbox {
                prepare()
                inWorktree("checkout", "-q", *options.toTypedArray())
                commitToMain("shared", "new\n")

                waitsUnchanged() shouldContain BRANCH
            }
        }
    }

    listOf("fetch", "commit-tree").forEach { command ->
        listOf(listOf("--detach"), listOf("-b", "other")).forEach { options ->
            test("a merge waits if the worktree leaves the branch before $command: $options") {
                gitSandbox {
                    prepare()
                    val work = commit("a", "1")
                    commitToMain("shared", "new\n")
                    beforeCommand = { words ->
                        if (command in words) inWorktree("checkout", "-q", *options.toTypedArray())
                    }

                    merge().shouldBeInstanceOf<TicketWaits>().message shouldContain BRANCH

                    inWorktree("rev-parse", "HEAD", BRANCH) shouldBe "$work\n$work"
                }
            }
        }
    }

    test("a merge waits without a worktree") {
        gitSandbox {
            prepare()
            folder.deleteRecursively()

            merge().shouldBeInstanceOf<TicketWaits>()
        }
    }

    test("a merge waits if the base branch does not exist") {
        gitSandbox {
            prepare()
            set(Setting.BASE_BRANCH, "no-such-branch")

            waitsUnchanged() shouldContain "no-such-branch"
        }
    }

    test("a merge waits if the base branch was deleted on origin") {
        gitSandbox {
            prepare()
            commit("a", "1")
            releaseBranch("release/1")
            origin.git("branch", "-D", "release/1")

            waitsUnchanged() shouldBe "origin/release/1 does not exist"
        }
    }

    test("a merge has the base branch that replaced one with the name of its folder on origin") {
        gitSandbox {
            prepare()
            val head = releaseBranch("release")
            origin.git("branch", "-m", "release", "release/1")
            set(Setting.BASE_BRANCH, "release/1")

            merge() shouldBe Ready(BRANCH, folder)

            inWorktree("rev-parse", "HEAD") shouldBe head
        }
    }

    test("a merge that loses the connection to origin after the fetch fails for now") {
        gitSandbox {
            prepare()
            beforeCommand = { words -> if ("--exit-code" in words) disconnect() }

            merge().shouldBeInstanceOf<TemporaryFailure>()
        }
    }

    test("a merge without a connection to origin fails for now") {
        gitSandbox {
            prepare()
            disconnect()

            merge().shouldBeInstanceOf<TemporaryFailure>()
        }
    }
})
