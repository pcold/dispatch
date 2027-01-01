package dev.pmcb.dispatch.queue

import dev.pmcb.dispatch.BoardIssue
import dev.pmcb.dispatch.FakeLinear
import dev.pmcb.dispatch.Linear
import dev.pmcb.dispatch.Relation
import dev.pmcb.dispatch.Secret
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.github.answering
import dev.pmcb.dispatch.github.failing
import dev.pmcb.dispatch.github.known
import dev.pmcb.dispatch.github.missing
import dev.pmcb.dispatch.http.HttpAnswer
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val NOT_READY = "could not ask Linear which issues are ready"
private const val OPEN_PULLS = "could not ask GitHub which pull requests are open"
private const val TEMPLATE = "@@TITLE@@ (@@TICKET@@)\nRules for @@TICKET@@.\n@@DESCRIPTION@@\nThe end."

private class QueueTest(val home: Path) {
    val server = FakeLinear()
    var gitHub = answering("[]")
    val log = mutableListOf<String>()
    val tickets: Path = home.resolve("tickets").createDirectories()

    fun pull(vararg settings: Pair<Setting<*>, String>) =
        TicketQueue(
            Linear(server, Secret(LINEAR_KEY), log::add),
            gitHub.reader(),
            engineSettings(home, Setting.PULL_LABEL to "ready", *settings),
            log::add,
        ).pull()

    fun textOf(ticket: String): String = tickets.resolve("$ticket.md").readText()

    fun files(): List<String> = tickets.listDirectoryEntries().map { it.name }.sorted()

    fun owned(owner: String, vararg descriptions: String?): List<String> {
        server.board += descriptions.mapIndexed { index, text -> BoardIssue("ABC-${index + 1}", description = text) }
        return pull(Setting.PULL_OWNER to owner).known()
    }
}

class TicketQueueSpec : FunSpec({
    fun queueTest(test: QueueTest.() -> Unit) = QueueTest(tempdir().toPath().toRealPath()).test()

    test("ready issues are pulled in the order of their priority and age") {
        queueTest {
            server.board +=
                listOf(
                    BoardIssue("ABC-1", createdAt = "2026-01-01T00:00:00.000Z"),
                    BoardIssue("ABC-2", priority = 0.0, createdAt = "2025-01-01T00:00:00.000Z"),
                    BoardIssue("ABC-3", priority = 1.0, createdAt = "2026-01-03T00:00:00.000Z"),
                    BoardIssue("ABC-6", createdAt = "2025-12-31T00:00:00.000Z"),
                    BoardIssue("ABC-7", priority = 1.0, createdAt = "2026-01-07T00:00:00.000Z"),
                )
            val inOrder = listOf("ABC-3", "ABC-7", "ABC-6", "ABC-1", "ABC-2")

            pull().known() shouldBe inOrder

            textOf("ABC-3") shouldBe "Title of ABC-3\n\nText of ABC-3\n"
            log shouldBe inOrder.map { "$it: queued, because its Linear issue is ready" }
        }
    }

    test("a repeated pull changes nothing") {
        queueTest {
            server.board += listOf(BoardIssue("ABC-2"), BoardIssue("ABC-1", priority = 1.0))
            pull().known() shouldBe listOf("ABC-1", "ABC-2")
            log.clear()
            server.posts.clear()

            pull().known() shouldBe listOf("ABC-1", "ABC-2")

            log.shouldBeEmpty()
            server.posts.size shouldBe 1
        }
    }

    test("every page counts and an issue on two pages is pulled once") {
        queueTest {
            server.pageSize = 2
            server.board += listOf(1, 2, 2, 3, 4).map { BoardIssue("ABC-$it", priority = 5.0 - it) }

            pull().known() shouldBe listOf("ABC-4", "ABC-3", "ABC-2", "ABC-1")

            log.size shouldBe 4
        }
    }

    test("a page without an answer pulls nothing") {
        queueTest {
            server.pageSize = 1
            server.board += listOf(BoardIssue("ABC-1"), BoardIssue("ABC-2"))
            server.hasCursors = false
            pull().known().shouldBeEmpty()
            server.hasCursors = true
            server.beforeAnswer = { if ("after" in server.variablesOf(it)) throw IOException("no answer in 10s") }
            pull().known().shouldBeEmpty()
            server.beforeAnswer = {}
            server.fixedAnswers += HttpAnswer(200, """{"errors":[{"message":"Internal error"}],"data":null}""")
            pull().known().shouldBeEmpty()
            server.board[1] = BoardIssue("ABC-2", createdAt = "yesterday")
            pull().known().shouldBeEmpty()

            files().shouldBeEmpty()
            log shouldBe
                listOf(
                    NOT_READY,
                    "could not ask Linear: no answer in 10s",
                    NOT_READY,
                    "$NOT_READY: Internal error",
                    NOT_READY,
                )
        }
    }

    test("no ready issue leaves the tickets that have a file") {
        queueTest {
            tickets.resolve("ABC-4.md").writeText("Mine")

            pull().known() shouldBe listOf("ABC-4")

            log.shouldBeEmpty()
        }
    }

    test("without an answer of Linear the ticket files are in the order of their number") {
        queueTest {
            server.board += listOf(BoardIssue("ABC-10"), BoardIssue("ABC-9", priority = 4.0))
            pull().known() shouldBe listOf("ABC-10", "ABC-9")
            server.disconnected = IOException("no answer in 10s")

            pull().known() shouldBe listOf("ABC-9", "ABC-10")
        }
    }

    test("an identifier that is no ticket of the team is skipped") {
        queueTest {
            server.board += listOf("XYZ-1", "ABC-0", "../ABC-1", "", "ABC-5").map { BoardIssue(it) }

            pull().known() shouldBe listOf("ABC-5")

            files() shouldBe listOf("ABC-5.md")
        }
    }

    test("without a label in the config Linear is not asked") {
        queueTest {
            server.board += BoardIssue("ABC-1")

            pull(Setting.PULL_LABEL to "").known().shouldBeEmpty()

            server.posts.shouldBeEmpty()
            log.shouldBeEmpty()
        }
    }

    test("the state and the label come from the config") {
        queueTest {
            server.board += BoardIssue("ABC-1")
            server.board += BoardIssue("ABC-2", state = "Up Next", label = "go \"now\"")
            server.board += BoardIssue("ABC-3", state = "Up Next")

            val settings = arrayOf(Setting.PULL_STATE to "Up Next", Setting.PULL_LABEL to "go \"now\"")
            pull(*settings).known() shouldBe listOf("ABC-2")
        }
    }

    test("without an owner in the config every issue matches") {
        queueTest { owned("", "Owner: a", "Text", null) shouldBe listOf("ABC-1", "ABC-2", "ABC-3") }
    }

    test("the first owner line decides") {
        queueTest {
            owned(
                "Agent One",
                "Intro\nOwner: agent one\nOwner: b",
                "Owner: b\nOwner: Agent One",
                "The owner: Agent One",
            ) shouldBe listOf("ABC-1")
        }
    }

    test("an owner line can have markers and emphasis and nested parentheses") {
        queueTest {
            owned(
                "**Agent One** (bot)",
                "* **Owner:** agent one (since May (EU))\r\nMore",
                "> # + - __OWNER__ :\u00A0_Agent One_\u2003",
                "Owner:Agent(x) One",
                "Owner: Agent One Two",
                "Owner: Agent One (open",
            ) shouldBe listOf("ABC-1", "ABC-2", "ABC-3")
        }
    }

    test("only ASCII letters match an owner in another case") {
        queueTest { owned("Émile", "Owner: ÉMILE", "Owner: émile") shouldBe listOf("ABC-1") }
    }

    test("an issue without an owner line has no owner") {
        queueTest { owned("a", null, "", "Owner a", "Owner:", "Owner: (a)", "Owner: a") shouldBe listOf("ABC-6") }
    }

    test("marks in the text of an issue stay as they are") {
        queueTest {
            val title = "A \"b\" $(touch x) & \$1 \\1 @@DESCRIPTION@@ @@TICKET@@"
            server.board += BoardIssue("ABC-1", title, "`touch x` @@TITLE@@ @@TICKET@@ \$HOME\n\\2 é")

            pull(Setting.TICKET_TEMPLATE to TEMPLATE)

            textOf("ABC-1") shouldBe
                "$title (ABC-1)\nRules for ABC-1.\n`touch x` @@TITLE@@ @@TICKET@@ \$HOME\n\\2 é\nThe end.\n"
        }
    }

    test("control characters in a title become spaces and a missing description is empty") {
        queueTest {
            server.board += BoardIssue("ABC-1", "a\nb\tc\u0085d", null)

            pull()

            textOf("ABC-1") shouldBe "a b c d\n\n\n"
        }
    }

    test("issues that block it and are not completed are its blockers") {
        queueTest {
            val relations =
                listOf(
                    Relation("ABC-12", "started"),
                    Relation("ABC-13", "completed"),
                    Relation("ABC-14", "canceled"),
                    Relation("ABC-15", "started", type = "related"),
                    Relation("XYZ-16", "backlog"),
                )
            server.board += BoardIssue("ABC-1", relations = relations)

            pull()

            textOf("ABC-1") shouldBe "Title of ABC-1\n\nText of ABC-1\n\nBlocked by: ABC-12, ABC-14, XYZ-16\n"
        }
    }

    test("more relations than one answer has block the ticket") {
        queueTest {
            server.board += BoardIssue("ABC-1", hasMoreRelations = true)

            pull()

            textOf("ABC-1").lines().dropLast(1).last() shouldBe "Blocked by: more relations than the engine reads"
        }
    }

    test("one issue without an answer about its blockers pulls nothing") {
        queueTest {
            server.board += listOf(BoardIssue("ABC-1"), BoardIssue("ABC-2", relations = null), BoardIssue("ABC-3"))

            pull().known().shouldBeEmpty()

            files().shouldBeEmpty()
            log shouldBe listOf("ABC-2: could not write its file or ask Linear what blocks it: No relations")
        }
    }

    test("an issue with an open pull request is not pulled") {
        queueTest {
            fun listed(title: String, branch: String, isFork: Boolean) =
                """{"number":8,"title":"$title","state":"OPEN","headRefName":"$branch","headRefOid":"a",""" +
                    """"baseRefName":"main","isDraft":true,"isCrossRepository":$isFork}"""
            val pulls =
                listOf(
                    listed("ABC-4: x", "b", isFork = false),
                    listed("x", "me/abc-5-x", isFork = false),
                    listed("ABC-6: x", "me/abc-6-x", isFork = true),
                )
            gitHub = answering("$pulls")
            server.board += listOf(BoardIssue("ABC-4"), BoardIssue("ABC-5"), BoardIssue("ABC-6"))

            pull().known() shouldBe listOf("ABC-6")

            files() shouldBe listOf("ABC-6.md")
        }
    }

    test("GitHub without an answer pulls nothing and is asked only for a new ticket") {
        queueTest {
            gitHub = failing()
            pull().known().shouldBeEmpty()
            gitHub.calls.shouldBeEmpty()
            server.board += listOf(BoardIssue("ABC-1"), BoardIssue("ABC-2"))

            pull().known().shouldBeEmpty()

            files().shouldBeEmpty()
            log shouldBe listOf("$OPEN_PULLS: HTTP 502: Bad Gateway")
        }
    }

    test("a ticket file that exists is kept and an empty one is replaced") {
        queueTest {
            server.board += listOf(BoardIssue("ABC-1"), BoardIssue("ABC-2"))
            tickets.resolve("ABC-1.md").writeText("My own text")
            tickets.resolve("ABC-2.md").writeText("")

            pull().known() shouldBe listOf("ABC-1", "ABC-2")

            textOf("ABC-1") shouldBe "My own text"
            textOf("ABC-2") shouldStartWith "Title of ABC-2"
        }
    }

    test("a ticket file that a person writes during the pull is kept") {
        queueTest {
            server.board += BoardIssue("ABC-1")
            server.beforeAnswer = { if ("id" in server.variablesOf(it)) tickets.resolve("ABC-1.md").writeText("Mine") }

            pull().known() shouldBe listOf("ABC-1")

            textOf("ABC-1") shouldBe "Mine"
        }
    }

    test("a deleted ticket file is written again with the current text") {
        queueTest {
            server.board += BoardIssue("ABC-1")
            pull()
            server.board[0] = BoardIssue("ABC-1", description = "New text")
            tickets.resolve("ABC-1.md").deleteExisting()

            pull()

            textOf("ABC-1") shouldContain "New text"
        }
    }

    test("an unfinished file of a killed pull is never used") {
        queueTest {
            server.disconnected = IOException("no answer in 10s")
            tickets.resolve("ABC-1.md.new").writeText("Old and unfin")
            tickets.resolve("ABC-2.pulled").writeText("Old")
            pull().known().shouldBeEmpty()
            server.disconnected = null
            server.board += BoardIssue("ABC-1")

            pull().known() shouldBe listOf("ABC-1")

            textOf("ABC-1") shouldBe "Title of ABC-1\n\nText of ABC-1\n"
            files() shouldBe listOf("ABC-1.md", "ABC-2.pulled")
        }
    }

    test("a file with another name is no ticket") {
        queueTest {
            listOf("1.md", "abc-2.md", "XYZ-3.md", "notes.md", "ABC-4.txt", "ABC-10.md", "ABC-9.md")
                .forEach { tickets.resolve(it).writeText("Text") }
            tickets.resolve("ABC-5.md").createDirectories()

            pull().known() shouldBe listOf("ABC-9", "ABC-10")
        }
    }

    test("a missing folder has no ticket and one that cannot be listed gives no answer") {
        queueTest {
            tickets.deleteExisting()
            pull().known().shouldBeEmpty()
            tickets.writeText("a file in its place")

            pull().missing() shouldContain "cannot list $tickets"
        }
    }

    test("a ticket file that cannot be written is logged") {
        queueTest {
            server.board += listOf(BoardIssue("ABC-1"), BoardIssue("ABC-2"), BoardIssue("ABC-3"))
            tickets.resolve("ABC-2.md.new").createDirectories()

            pull().known() shouldBe listOf("ABC-1")

            log.last() shouldStartWith "ABC-2: could not write its file or ask Linear what blocks it: "
            files() shouldBe listOf("ABC-1.md", "ABC-2.md.new")
        }
    }

    test("other ticket files come before ready issues") {
        queueTest {
            listOf(3, 20, 101).forEach { tickets.resolve("ABC-$it.md").writeText("Text") }
            server.board += listOf(BoardIssue("ABC-2"), BoardIssue("ABC-3"))

            pull().known() shouldBe listOf("ABC-20", "ABC-101", "ABC-2", "ABC-3")
        }
    }
})
