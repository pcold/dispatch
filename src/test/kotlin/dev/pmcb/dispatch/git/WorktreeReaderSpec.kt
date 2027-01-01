package dev.pmcb.dispatch.git

import dev.pmcb.dispatch.Setting
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeText

@OptIn(ExperimentalPathApi::class)
class WorktreeReaderSpec : FunSpec({
    fun GitSandbox.changes() = read().worktree.shouldBeInstanceOf<Worktree.Created>().changes

    test("a ticket that was never started has no branch and no worktree") {
        gitSandbox {
            read() shouldBe TicketCheckout(folder, Worktree.Missing(null), null, null, null, 0)
        }
    }

    test("a created worktree has its branch and its local head") {
        gitSandbox {
            prepare()
            val head = commit("a", "1")

            read() shouldBe
                TicketCheckout(folder, Worktree.Created(BRANCH, head, emptyList()), BRANCH, head, null, 1)
        }
    }

    test("changed and staged and deleted and untracked files are uncommitted but ignored ones are not") {
        gitSandbox {
            prepare()
            commit("old name", "a long enough text to be found as a rename\n")
            commit("deleted", "")
            inWorktree("mv", "old name", "new\nname")
            inWorktree("rm", "-q", "deleted")
            write("shared", "changed")
            write("folder/ü \"x\"", "")
            write("build.log", "")
            inWorktree("config", "status.showUntrackedFiles", "no")

            changes().shouldContainExactlyInAnyOrder("old name", "new\nname", "deleted", "shared", "folder/")
        }
    }

    test("a pushed commit is on origin and not unpushed") {
        gitSandbox {
            prepare()
            val pushed = commit("a", "1")
            push()
            val local = commit("a", "2")

            val checkout = read()

            listOf(checkout.localHead, checkout.originHead, checkout.unpushed) shouldBe listOf(local, pushed, 1)
        }
    }

    test("a commit that someone else pushed is the head on origin before a fetch") {
        gitSandbox {
            prepare()
            push()
            origin.git("checkout", "-q", BRANCH)
            origin.write("theirs", "")
            origin.commit()

            read().originHead shouldBe origin.git("rev-parse", "HEAD")
        }
    }

    test("a pushed commit counts as unpushed until the newer head on origin is fetched") {
        gitSandbox {
            prepare()
            commit("a", "1")
            push()
            origin.git("checkout", "-q", BRANCH)
            origin.write("theirs", "")
            origin.commit()
            val beforeFetch = read().unpushed
            inWorktree("fetch", "-q", "origin")

            listOf(beforeFetch, read().unpushed) shouldBe listOf(1, 0)
        }
    }

    test("a branch that was deleted on origin is not on origin and its commits are unpushed") {
        gitSandbox {
            prepare()
            commit("a", "1")
            push()
            origin.git("branch", "-D", BRANCH)

            val checkout = read()

            listOf(checkout.originHead, checkout.unpushed) shouldBe listOf(null, 1)
        }
    }

    test("a commit is unpushed after origin moved its branch to another one") {
        gitSandbox {
            prepare()
            commit("a", "1")
            push()
            origin.git("branch", "-f", BRANCH, "main")

            val checkout = read()

            listOf(checkout.originHead, checkout.unpushed) shouldBe listOf(origin.git("rev-parse", "main"), 1)
        }
    }

    test("a branch that is only on origin belongs to the ticket") {
        gitSandbox {
            prepare()
            val head = commit("a", "1")
            push()
            forgetWorktree()

            read(Ticket("ABC-1", "New title")) shouldBe
                TicketCheckout(folder, Worktree.Missing(null), BRANCH, null, head, 0)
        }
    }

    test("a deleted worktree is missing but its branch and commits are not") {
        gitSandbox {
            prepare()
            val head = commit("a", "1")
            folder.deleteRecursively()

            read() shouldBe
                TicketCheckout(folder, Worktree.Missing(Registration("$folder", BRANCH, head)), BRANCH, head, null, 1)
        }
    }

    test("a detached worktree is still the one of the ticket and its commits are unpushed") {
        gitSandbox {
            prepare()
            inWorktree("checkout", "-q", "--detach")
            val head = commit("a", "1")

            val checkout = read()

            checkout.worktree shouldBe Worktree.Created(null, head, emptyList())
            listOf(checkout.branch, checkout.unpushed) shouldBe listOf(BRANCH, 1)
        }
    }

    test("a commit that only a deleted worktree has is unpushed") {
        gitSandbox {
            prepare()
            inWorktree("checkout", "-q", "--detach")
            val head = commit("a", "1")
            folder.deleteRecursively()

            val checkout = read()

            checkout.worktree shouldBe Worktree.Missing(Registration("$folder", null, head))
            checkout.unpushed shouldBe 1
        }
    }

    test("a worktree that a session switched to another branch is still the one of the ticket") {
        gitSandbox {
            prepare()
            inWorktree("checkout", "-q", "-b", "other")

            val checkout = read()

            checkout.worktree.shouldBeInstanceOf<Worktree.Created>().branch shouldBe "other"
            checkout.branch shouldBe BRANCH
        }
    }

    test("a worktree on a branch without commits has no head") {
        gitSandbox {
            prepare()
            inWorktree("checkout", "-q", "--orphan", "new")

            read().worktree.shouldBeInstanceOf<Worktree.Created>().head shouldBe null
        }
    }

    mapOf<String, GitSandbox.() -> Unit>(
        "an empty folder" to { folder.createDirectories() },
        "a file" to { folder.parent.createDirectories().resolve("abc-1").writeText("") },
        "a clone" to { repository.git("clone", "-q", "${origin.folder}", "$folder") },
        "a clone in the place of a deleted worktree" to {
            prepare()
            folder.deleteRecursively()
            repository.git("clone", "-q", "${origin.folder}", "$folder")
        },
        "a worktree of another clone after a deleted one" to {
            prepare()
            folder.deleteRecursively()
            repository.git("clone", "-q", "${origin.folder}", "$root/clone")
            repository.gitIn(root.resolve("clone"), "worktree", "add", "-q", "-b", BRANCH, "$folder")
        },
        "a worktree of a person" to { repository.git("worktree", "add", "-q", "-b", "mine", "$folder") },
    ).forEach { (name, create) ->
        test("$name in the place of the worktree is foreign") {
            gitSandbox {
                create()

                read().worktree shouldBe Worktree.Foreign
            }
        }
    }

    test("a ticket does not get the branch of another one whose number starts the same") {
        gitSandbox {
            val other = Ticket("ABC-10", "Other")
            prepare(other)

            val seen = readAll(ticket, other).shouldBeInstanceOf<Observation.Seen>().checkouts

            seen.mapValues { it.value.branch } shouldBe mapOf("ABC-1" to null, "ABC-10" to "dispatch/abc-10-other")
        }
    }

    test("the branch in the worktree comes before the one of the title") {
        gitSandbox {
            prepare(Ticket("ABC-1", "Old title"))
            repository.git("branch", BRANCH, "origin/main")

            read().branch shouldBe "dispatch/abc-1-old-title"
        }
    }

    test("the branch of the title comes before other branches of the ticket") {
        gitSandbox {
            listOf("dispatch/abc-1-a", BRANCH, "dispatch/abc-1-z").forEach { repository.git("branch", it) }

            read().branch shouldBe BRANCH
        }
    }

    test("a worktree root can be a link and have a space and a line break in its name") {
        gitSandbox {
            root.resolve("real\n root").createDirectories()
            root.resolve("li nk").createSymbolicLinkPointingTo(root.resolve("real\n root"))
            set(Setting.WORKTREE_ROOT, "$root/li nk")
            prepare()

            read().worktree.shouldBeInstanceOf<Worktree.Created>().branch shouldBe BRANCH
            folder.deleteRecursively()
            read().worktree.shouldBeInstanceOf<Worktree.Missing>()
        }
    }

    test("a damaged worktree does not hide the other tickets") {
        gitSandbox {
            val other = Ticket("ABC-2", "Other")
            prepare()
            prepare(other)
            repository.folder.resolve(".git/worktrees/abc-1/index").writeText("damaged")

            val seen = readAll(ticket, other).shouldBeInstanceOf<Observation.Seen>().checkouts

            seen.getValue("ABC-1").worktree.shouldBeInstanceOf<Worktree.Damaged>().message shouldContain "index"
            seen.getValue("ABC-2").worktree.shouldBeInstanceOf<Worktree.Created>()
        }
    }

    test("nothing is observed without a connection to origin") {
        gitSandbox {
            disconnect()

            readAll(ticket).shouldBeInstanceOf<TemporaryFailure>().message shouldContain "ls-remote"
        }
    }
})
