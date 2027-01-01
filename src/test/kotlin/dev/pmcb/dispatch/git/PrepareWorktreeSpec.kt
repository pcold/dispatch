package dev.pmcb.dispatch.git

import dev.pmcb.dispatch.Setting
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.paths.shouldExist
import io.kotest.matchers.paths.shouldNotExist
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.deleteRecursively
import kotlin.io.path.moveTo
import kotlin.io.path.readText
import kotlin.io.path.writeText

@OptIn(ExperimentalPathApi::class)
class PrepareWorktreeSpec : FunSpec({
    test("a new ticket gets a worktree and a branch from the newest base branch") {
        gitSandbox {
            val newest = commitToMain("new", "")

            prepare() shouldBe Ready(BRANCH, folder)

            inWorktree("rev-parse", "HEAD") shouldBe newest
            inWorktree("branch", "--show-current") shouldBe BRANCH
        }
    }

    test("a new branch uses BRANCH_PREFIX and starts from BASE_BRANCH") {
        gitSandbox {
            origin.git("branch", "release/1")
            commitToMain("new", "")
            set(Setting.BRANCH_PREFIX, "team/bot")
            set(Setting.BASE_BRANCH, "release/1")

            prepare() shouldBe Ready("team/bot/abc-1-fix-the-thing", folder)

            inWorktree("rev-parse", "HEAD") shouldBe origin.git("rev-parse", "release/1")
        }
    }

    listOf(null, "").forEach { text ->
        test("a ticket without text is stuck and creates nothing: $text") {
            gitSandbox {
                prepare(Ticket("ABC-1", text)) shouldBe Stuck(StuckReason.NO_TICKET_FILE)

                folder.shouldNotExist()
            }
        }
    }

    test("a worktree that is there stays as it is") {
        gitSandbox {
            prepare()
            commit("a", "1")
            write("unsaved", "mine")

            prepare(Ticket("ABC-1", "New title")) shouldBe Ready(BRANCH, folder)

            folder.resolve("unsaved").readText() shouldBe "mine"
            inWorktree("log", "-1", "--format=%s") shouldBe "work"
        }
    }

    test("a missing worktree is created again on its branch after the title changed") {
        gitSandbox {
            prepare()
            val head = commit("a", "1")
            folder.deleteRecursively()

            prepare(Ticket("ABC-1", "New title")) shouldBe Ready(BRANCH, folder)

            inWorktree("rev-parse", "HEAD") shouldBe head
        }
    }

    listOf(true, false).forEach { hasBranch ->
        test("a commit that only a deleted worktree has makes the ticket stuck, branch of the ticket: $hasBranch") {
            gitSandbox {
                prepare()
                inWorktree("checkout", "-q", "--detach")
                val head = commit("a", "1")
                if (!hasBranch) repository.git("branch", "-D", BRANCH)
                folder.deleteRecursively()

                prepare() shouldBe Stuck(StuckReason.NO_WORKTREE, "only the deleted worktree has commit $head")

                repository.git("worktree", "list", "--porcelain") shouldContain head
                repository.git("branch", "saved", head)
                prepare() shouldBe Ready(BRANCH, folder)
            }
        }
    }

    listOf("moves" to "main", "deletes" to null).forEach { (change, target) ->
        test("a pushed commit of a deleted worktree is kept if origin $change the branch") {
            gitSandbox {
                prepare()
                inWorktree("checkout", "-q", "--detach")
                val head = commit("a", "1")
                push()
                folder.deleteRecursively()
                if (target == null) origin.git("branch", "-D", BRANCH) else origin.git("branch", "-f", BRANCH, target)

                prepare() shouldBe Stuck(StuckReason.NO_WORKTREE, "only the deleted worktree has commit $head")

                repository.git("worktree", "list", "--porcelain") shouldContain head
            }
        }
    }

    test("a commit that only a deleted base branch and a deleted worktree had is kept") {
        gitSandbox {
            prepare()
            val head = releaseBranch("release/1")
            inWorktree("checkout", "-q", "--detach", head)
            folder.deleteRecursively()
            origin.git("branch", "-D", "release/1")

            prepare() shouldBe Stuck(StuckReason.NO_WORKTREE, "only the deleted worktree has commit $head")

            repository.git("worktree", "list", "--porcelain") shouldContain head
        }
    }

    listOf("folder", "root").forEach { deleted ->
        test("a worktree behind a link is created again after its $deleted was deleted") {
            gitSandbox {
                root.resolve("real").createDirectories()
                root.resolve("link").createSymbolicLinkPointingTo(root.resolve("real"))
                set(Setting.WORKTREE_ROOT, "$root/link/wt")
                prepare()
                val head = commit("a", "1")
                (if (deleted == "root") folder.parent else folder).deleteRecursively()

                prepare() shouldBe Ready(BRANCH, folder)

                inWorktree("rev-parse", "HEAD") shouldBe head
                repository.git("worktree", "list").lines().size shouldBe 2
            }
        }
    }

    test("a worktree root that is a broken link makes the ticket stuck and stays registered") {
        gitSandbox {
            root.resolve("real").createDirectories()
            root.resolve("link").createSymbolicLinkPointingTo(root.resolve("real"))
            set(Setting.WORKTREE_ROOT, "$root/link")
            prepare()
            root.resolve("real").moveTo(root.resolve("unmounted"))

            prepare().shouldBeInstanceOf<Stuck>().reason shouldBe StuckReason.NO_WORKTREE

            root.resolve("unmounted").moveTo(root.resolve("real"))
            prepare() shouldBe Ready(BRANCH, folder)
        }
    }

    test("a deleted worktree that is locked makes the ticket stuck") {
        gitSandbox {
            prepare()
            inWorktree("checkout", "-q", "--detach")
            repository.git("worktree", "lock", "$folder")
            folder.deleteRecursively()

            prepare().shouldBeInstanceOf<Stuck>().detail shouldContain "locked"

            repository.git("worktree", "unlock", "$folder")
            prepare() shouldBe Ready(BRANCH, folder)
        }
    }

    test("a worktree that appears during the fetch is not removed") {
        gitSandbox {
            beforeCommand = { words ->
                if ("fetch" in words) {
                    repository.git("worktree", "add", "-q", "-b", "mine", "$folder", "origin/main")
                    write("build.log", "mine")
                }
            }

            prepare() shouldBe Stuck(StuckReason.OTHER_DIRECTORY, "$folder")

            folder.resolve("build.log").readText() shouldBe "mine"
        }
    }

    test("a local branch without a worktree is continued") {
        gitSandbox {
            prepare()
            val head = commit("a", "1")
            repository.git("worktree", "remove", "$folder")

            prepare() shouldBe Ready(BRANCH, folder)

            inWorktree("rev-parse", "HEAD") shouldBe head
        }
    }

    test("a branch that is only on origin is continued") {
        gitSandbox {
            prepare()
            val head = commit("a", "1")
            push()
            forgetWorktree()
            repository.git("update-ref", "-d", "refs/remotes/origin/$BRANCH")

            prepare() shouldBe Ready(BRANCH, folder)

            inWorktree("rev-parse", "HEAD") shouldBe head
        }
    }

    test("a branch that was deleted on origin is not continued") {
        gitSandbox {
            prepare()
            commit("a", "1")
            push()
            forgetWorktree()
            origin.git("branch", "-D", BRANCH)

            prepare() shouldBe Ready(BRANCH, folder)

            inWorktree("rev-parse", "HEAD") shouldBe origin.git("rev-parse", "main")
        }
    }

    test("a folder that the engine did not create makes the ticket stuck and stays") {
        gitSandbox {
            write("mine", "")

            prepare() shouldBe Stuck(StuckReason.OTHER_DIRECTORY, "$folder")

            folder.resolve("mine").shouldExist()
            repository.git("branch", "--list", "dispatch/*") shouldBe ""
        }
    }

    test("a branch that is checked out elsewhere makes the ticket stuck") {
        gitSandbox {
            repository.git("checkout", "-q", "-b", BRANCH)

            val stuck = prepare().shouldBeInstanceOf<Stuck>()

            stuck.reason shouldBe StuckReason.NO_WORKTREE
            stuck.detail shouldContain BRANCH
        }
    }

    test("a base branch that does not exist makes the ticket stuck") {
        gitSandbox {
            set(Setting.BASE_BRANCH, "no-such-branch")

            prepare().shouldBeInstanceOf<Stuck>().reason shouldBe StuckReason.NO_WORKTREE
        }
    }

    test("a base branch that was deleted on origin starts no new branch but an old one goes on") {
        gitSandbox {
            origin.git("branch", "release/1")
            set(Setting.BASE_BRANCH, "release/1")
            prepare() shouldBe Ready(BRANCH, folder)
            origin.git("branch", "-D", "release/1")

            prepare(Ticket("ABC-2", "Other")) shouldBe Stuck(StuckReason.NO_WORKTREE, "origin/release/1 does not exist")

            repository.git("branch", "--list", "dispatch/abc-2*") shouldBe ""
            folder.deleteRecursively()
            prepare() shouldBe Ready(BRANCH, folder)
        }
    }

    test("a preparation that loses the connection to origin after the fetch fails for now") {
        gitSandbox {
            beforeCommand = { words -> if ("--exit-code" in words) disconnect() }

            prepare().shouldBeInstanceOf<TemporaryFailure>()

            folder.shouldNotExist()
        }
    }

    test("a damaged worktree makes the ticket stuck and stays") {
        gitSandbox {
            prepare()
            write("unsaved", "")
            repository.folder.resolve(".git/worktrees/abc-1/index").writeText("damaged")

            prepare().shouldBeInstanceOf<Stuck>().reason shouldBe StuckReason.NO_WORKTREE

            folder.resolve("unsaved").shouldExist()
        }
    }

    test("a plain push goes to the own branch even if the host tracks the base branch") {
        gitSandbox {
            repository.git("config", "branch.autoSetupMerge", "true")
            repository.git("config", "push.default", "upstream")
            val main = origin.git("rev-parse", "main")
            prepare()
            val head = commit("a", "1")

            inWorktree("push", "-q")

            origin.git("rev-parse", BRANCH, "main") shouldBe "$head\n$main"
            inWorktree("rev-parse", "--abbrev-ref", "@{upstream}") shouldBe "origin/$BRANCH"
        }
    }

    test("a branch that tracks the base branch tracks its own one after each preparation") {
        gitSandbox {
            repository.git("branch", "-q", "--track", BRANCH, "origin/main")
            prepare()
            repository.git("config", "branch.$BRANCH.merge") shouldBe "refs/heads/$BRANCH"
            repository.git("branch", "-q", "--set-upstream-to=origin/main", BRANCH)
            repository.git("config", "--add", "branch.$BRANCH.merge", "refs/heads/second")
            repository.git("config", "branch.$BRANCH.pushRemote", "elsewhere")

            prepare()

            repository.git("config", "--get-all", "branch.$BRANCH.merge") shouldBe "refs/heads/$BRANCH"
            repository.git("config", "branch.$BRANCH.remote") shouldBe "origin"
            repository.git("config", "branch.$BRANCH.pushRemote") shouldBe "origin"
        }
    }

    test("a preparation without a connection to origin fails for now and creates nothing") {
        gitSandbox {
            disconnect()

            prepare().shouldBeInstanceOf<TemporaryFailure>()

            folder.shouldNotExist()
        }
    }

    test("a git config that another process has locked is a temporary failure") {
        gitSandbox {
            prepare()
            val lock = repository.folder.resolve(".git/config.lock").apply { writeText("") }
            prepare().shouldBeInstanceOf<TemporaryFailure>().message shouldContain "config"
            lock.toFile().delete()

            prepare() shouldBe Ready(BRANCH, folder)
        }
    }
})
