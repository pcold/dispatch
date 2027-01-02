package dev.pmcb.dispatch.queue

import dev.pmcb.dispatch.FakeLinear
import dev.pmcb.dispatch.FiledIssue
import dev.pmcb.dispatch.Linear
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.github.FakeGitHub
import dev.pmcb.dispatch.github.finding
import dev.pmcb.dispatch.github.history
import dev.pmcb.dispatch.github.link
import dev.pmcb.dispatch.github.reviewed
import dev.pmcb.dispatch.process.Outcome
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import java.io.IOException
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val TITLE = "Make the build fail on recurring review findings: "
private const val FILED = "queued, because its rule issue for the category naming waits"
private const val MARKER = "dispatch-rule:example-owner/example-repo:"
private const val TEXT =
    """Make the build fail on recurring review findings: naming

The AI review keeps finding problems of the category "naming" in different pull requests. Add a lint,
formatter, test or harness rule that makes the build fail on this class of problem, so that it cannot come back.

The latest findings:

- DEFECT in [PR #5](https://github.com/example-owner/example-repo/pull/5): https://github.com/o/r/pull/7#r5
- NIT in [PR #6](https://github.com/example-owner/example-repo/pull/6): https://github.com/o/r/pull/7#r6
- DEFECT in [PR #7](https://github.com/example-owner/example-repo/pull/7): https://github.com/o/r/pull/7#r7

The engine finds this ticket by the next line, so do not change it.

`dispatch-rule:example-owner/example-repo:naming`
"""

private class RuleTest(val home: Path) {
    val server = FakeLinear()
    val log = mutableListOf<String>()
    val pulls = mutableListOf<String>()
    val gitHub = FakeGitHub { Outcome(0, history(*pulls.toTypedArray())) }

    fun found(category: String, vararg numbers: Int, severity: String = "DEFECT", day: Int = 2) {
        val at = "2026-01-${"$day".padStart(2, '0')}T00:00:00Z"
        pulls += numbers.map { reviewed(it, listOf(finding(it, category, severity, at))) }
    }

    fun file(vararg settings: Pair<Setting<*>, String>): List<String> {
        val all = engineSettings(home, *settings)
        val linear = Linear(server, all[Setting.LINEAR_API_KEY], log::add)
        return RuleTickets(linear, gitHub.reader(), all, log::add).fileAndListWaiting()
    }

    fun filed(vararg settings: Pair<Setting<*>, String>): List<String> {
        file(*settings)
        return server.filed.map { it.title.removePrefix(TITLE) }
    }

    fun close(state: String, completedAt: String? = null) {
        server.filed += server.filed.removeLast().copy(state = state, completedAt = completedAt)
    }

    fun fileOf(ticket: String): Path = home.resolve("tickets/$ticket.md")
}

class RuleTicketsSpec : FunSpec({
    fun ruleTest(test: RuleTest.() -> Unit) = RuleTest(tempdir().toPath().toRealPath()).test()

    test("findings in two pull requests file one ticket that links them") {
        ruleTest {
            found("naming", 5)
            found("naming", 6, severity = "NIT")
            found("naming", 7)

            file() shouldBe listOf("ABC-101")
            file() shouldBe listOf("ABC-101")

            val issue = server.filed.single()
            fileOf("ABC-101").readText() shouldBe TEXT
            "${issue.title}\n\n${issue.description}\n" shouldBe TEXT
            issue.team to issue.priority shouldBe ("team-uuid" to 1)
            UUID.fromString(issue.id).run { version() to variant() } shouldBe (4 to 2)
            log shouldBe listOf("ABC-101: $FILED")
        }
    }

    test("several findings in one pull request count once") {
        ruleTest {
            val twice = listOf(finding(5, "naming"), finding(5, "naming"))
            pulls += reviewed(5, twice, twice)
            filed().shouldBeEmpty()

            found("naming", 7)
            filed() shouldBe listOf("naming")
        }
    }

    test("each severity has its own threshold") {
        ruleTest {
            found("docs", 1, 2, severity = "NIT")
            found("docs", 3)
            filed().shouldBeEmpty()

            found("docs", 4, severity = "NIT")
            filed() shouldBe listOf("docs")

            server.nextIdentifier = "ABC-102"
            found("tests", 1, 2, severity = "NEEDS JUSTIFICATION")
            filed() shouldBe listOf("docs", "tests")
        }
    }

    test("the thresholds come from the config and zero turns them off") {
        ruleTest {
            found("naming", 1, 2, 3)
            found("naming", 1, 2, 3, severity = "NIT")

            filed(Setting.RULE_AFTER_DEFECTS to "0", Setting.RULE_AFTER_NITS to "0").shouldBeEmpty()
            filed(Setting.RULE_AFTER_DEFECTS to "4", Setting.RULE_AFTER_NITS to "4").shouldBeEmpty()
            filed(Setting.RULE_AFTER_DEFECTS to "4", Setting.RULE_AFTER_NITS to "3") shouldBe listOf("naming")
        }
    }

    test("a rule ticket links the latest twenty findings") {
        ruleTest {
            (21 downTo 1).forEach { found("naming", it, day = it) }

            file()

            val links = fileOf("ABC-101").readText().lines().filter { it.startsWith("- ") }
            links.map { it.substringAfterLast("#r").toInt() } shouldBe (2..21).toList()
        }
    }

    test("a category that is no class of problem files nothing") {
        ruleTest {
            listOf("", "other", "Naming", "two words", "../naming").forEach { found(it, 1, 2, 3) }

            filed().shouldBeEmpty()
        }
    }

    test("a category with a hyphen files a ticket and is found again by its marker") {
        ruleTest {
            found("logic-error", 1, 2)

            file() shouldBe listOf("ABC-101")
            file() shouldBe listOf("ABC-101")

            server.filed.single().title shouldBe "${TITLE}logic-error"
            fileOf("ABC-101").readText().lines() shouldContain "`${MARKER}logic-error`"
        }
    }

    test("findings with an unknown category are logged with their number and the latest one") {
        ruleTest {
            found("new-one", 2, 1)
            found("new-one", 3, severity = "NIT", day = 9)
            found("Docs\u0007", 4)
            found("", 5, 6)
            found("other", 5, 6)

            filed().shouldBeEmpty()

            val start = "rules: cannot parse the category"
            log shouldBe
                listOf(
                    "$start \"new-one\", findings that count for no rule: 3, the latest: ${link("r3")}",
                    "$start \"Docs \", findings that count for no rule: 1, the latest: ${link("r4")}",
                )
        }
    }

    test("an unknown category in a marker line is logged and its issue is no rule ticket") {
        ruleTest {
            val lines = listOf("namings", "", "other", "docs").joinToString("\n") { "`$MARKER$it`" }
            server.filed += FiledIssue("a", "ABC-1", TITLE, lines, state = "canceled")
            server.filed += FiledIssue("b", "ABC-2", TITLE, "`${MARKER}Logic-error`")

            file().shouldBeEmpty()

            log shouldBe
                listOf("namings" to 1, "" to 1, "Logic-error" to 2).map { (tag, number) ->
                    "rules: cannot parse the category \"$tag\" in the marker line of ABC-$number"
                }
        }
    }

    test("a line that only starts and ends like a marker line is not logged") {
        ruleTest {
            val lines = listOf("`${MARKER}naming` is checked by `lint.sh`", "`$MARKER` or `${MARKER}docs`")
            server.filed += FiledIssue("a", "ABC-1", "Follow-up", lines.joinToString("\n"))

            file().shouldBeEmpty()

            log.shouldBeEmpty()
        }
    }

    test("pull requests without findings file nothing") {
        ruleTest {
            filed().shouldBeEmpty()
            pulls += listOf(reviewed(1), reviewed(2))
            filed().shouldBeEmpty()

            log.shouldBeEmpty()
        }
    }

    test("without the review history nothing is filed") {
        ruleTest {
            found("naming", 1, 2)
            gitHub.answer = { Outcome(1, errors = "HTTP 502\n") }

            filed().shouldBeEmpty()

            log shouldBe listOf("rules: could not read the review findings from GitHub: HTTP 502")
        }
    }

    test("without a key nothing is filed") {
        ruleTest {
            found("naming", 1, 2)

            filed(Setting.LINEAR_API_KEY to "").shouldBeEmpty()

            gitHub.calls.shouldBeEmpty()
            server.posts.shouldBeEmpty()
            log.shouldBeEmpty()
        }
    }

    test("a rule ticket is not filed again while it is open or declined") {
        ruleTest {
            found("naming", 1, 2)
            filed() shouldBe listOf("naming")
            found("naming", 3, 4, day = 20)
            listOf("triage", "started", "canceled", "duplicate", "paused").forEach { state ->
                close(state, completedAt = "2026-01-03T00:00:00.000Z")
                filed() shouldBe listOf("naming")
            }

            server.nextIdentifier = "ABC-102"
            found("docs", 3, 4)
            file() shouldBe listOf("ABC-102")
        }
    }

    test("a rule ticket is filed again if findings recur after it is done") {
        ruleTest {
            found("naming", 1, 2)
            file()
            close("completed", "2026-01-05T00:00:00.000Z")
            server.nextIdentifier = "ABC-102"
            found("naming", 3, day = 5)
            found("naming", 4, day = 6)
            file().shouldBeEmpty()
            server.filed.size shouldBe 1

            found("naming", 5, day = 7)
            file() shouldBe listOf("ABC-102")
            file() shouldBe listOf("ABC-102")

            server.filed.map { it.id }.toSet().size shouldBe 2
            fileOf("ABC-102").readText() shouldNotContain "#r3\n"
        }
    }

    test("the last completion counts and a missing one files nothing") {
        ruleTest {
            val done = FiledIssue("a", "ABC-1", TITLE, "`${MARKER}naming`", state = "completed")
            server.filed += done.copy(completedAt = "2026-01-09T00:00:00.000Z")
            server.filed += done.copy(completedAt = "2026-01-03T00:00:00.000Z")
            found("naming", 1, 2, day = 5)
            file().shouldBeEmpty()

            found("naming", 3, 4, day = 10)
            server.filed += done
            file().shouldBeEmpty()

            server.filed.removeLast()
            file() shouldBe listOf("ABC-101")
        }
    }

    test("a deleted rule issue is not filed again under another id") {
        ruleTest {
            found("naming", 1, 2)
            file()
            server.filed.clear()

            filed().shouldBeEmpty()

            log.last() shouldStartWith "rules: could not file a ticket for the category naming: "
        }
    }

    test("a waiting rule ticket is listed also if its category does not recur any more") {
        ruleTest {
            found("naming", 1, 2)
            file()
            file(Setting.RULE_AFTER_DEFECTS to "0") shouldBe listOf("ABC-101")

            pulls.clear()
            file() shouldBe listOf("ABC-101")

            gitHub.answer = { Outcome(1, errors = "HTTP 502\n") }
            file() shouldBe listOf("ABC-101")

            close("started")
            file().shouldBeEmpty()
        }
    }

    test("every waiting issue of a category is listed and gets its ticket file") {
        ruleTest {
            found("naming", 1, 2)
            val first = FiledIssue("a", "ABC-1", TITLE, "`${MARKER}naming`")
            server.filed += first
            server.filed += first.copy(id = "b", identifier = "ABC-2", state = "started")
            server.filed += first.copy(id = "c", identifier = "ABC-3")

            file() shouldBe listOf("ABC-1", "ABC-3")

            listOf("ABC-1", "ABC-2", "ABC-3").filter { fileOf(it).exists() } shouldBe listOf("ABC-1", "ABC-3")
            server.filed.size shouldBe 3
        }
    }

    test("an issue with the markers of two categories is listed once") {
        ruleTest {
            val text = "`${MARKER}docs`\n`${MARKER}naming`"
            server.filed += FiledIssue("a", "ABC-1", TITLE, text)

            file() shouldBe listOf("ABC-1")
        }
    }

    test("a rule issue in the archive or the trash is declined and only a person deletes its ticket file") {
        ruleTest {
            found("naming", 1, 2)
            file()
            server.filed += server.filed.removeLast().copy(archivedAt = "2026-01-03T00:00:00.000Z")

            file().shouldBeEmpty()
            fileOf("ABC-101").readText() shouldStartWith TITLE

            fileOf("ABC-101").deleteExisting()
            file().shouldBeEmpty()
            fileOf("ABC-101").exists() shouldBe false
            server.filed.size shouldBe 1
        }
    }

    test("a lost answer does not file a second issue") {
        ruleTest {
            found("naming", 1, 2)
            server.beforeAnswer = { if (server.filed.isNotEmpty()) throw IOException("no answer in 10s") }
            file().shouldBeEmpty()
            fileOf("ABC-101").exists() shouldBe false

            server.beforeAnswer = {}
            file() shouldBe listOf("ABC-101")

            server.filed.size shouldBe 1
            fileOf("ABC-101").readText() shouldStartWith TITLE
        }
    }

    test("an issue that the search does not show yet is not filed twice") {
        ruleTest {
            found("naming", 1, 2)
            file()
            server.showsFiled = false
            filed() shouldBe listOf("naming")

            server.showsFiled = true
            file() shouldBe listOf("ABC-101")
        }
    }

    test("a marker counts only for its own repository and category") {
        ruleTest {
            val issue = FiledIssue("a", "ABC-1", TITLE, "`${MARKER}naming`", state = "canceled")
            val otherRepository = "`dispatch-rule:example-owner/exampleXrepo:naming`"
            val others = listOf(otherRepository, "`$MARKER`", "`${MARKER}namings`")
            server.filed += others.map { issue.copy(description = it) }
            server.filed += issue.copy(description = null)
            found("naming", 1, 2)

            file(Setting.GH_REPO to "example-owner/example.repo") shouldBe listOf("ABC-101")
            server.nextIdentifier = "ABC-102"
            file() shouldBe listOf("ABC-102")
        }
    }

    test("a marker counts only as a whole line") {
        ruleTest {
            val line = "`${MARKER}naming`"
            val quotes = listOf("The lint of $line misses files.", "$line is wrong.", "- $line")
            server.filed += quotes.map { FiledIssue("a", "ABC-1", "Follow-up", it, state = "backlog") }
            found("naming", 1, 2)
            file() shouldBe listOf("ABC-101")
            fileOf("ABC-1").exists() shouldBe false
        }
        ruleTest {
            val text = "`${MARKER}docs` is no rule.\r\n`${MARKER}naming`  \r\nMore text."
            server.filed += FiledIssue("a", "ABC-1", TITLE, text, state = "canceled")
            found("naming", 1, 2)
            found("docs", 1, 2)
            file() shouldBe listOf("ABC-101")
            server.filed.last().title shouldBe "${TITLE}docs"
        }
    }

    test("a request that fails is tried again in the next tick") {
        ruleTest {
            found("naming", 1, 2)
            server.disconnected = IOException("no answer in 10s")
            file()
            server.disconnected = null
            server.teamIds = emptyList()
            file()
            server.teamIds = listOf("team-uuid")
            server.hasMoreFiled = true
            file()
            server.hasMoreFiled = false
            server.createError = "Invalid scope: write required"
            file().shouldBeEmpty()

            log shouldBe
                listOf(
                    "could not ask Linear: no answer in 10s",
                    "rules: could not ask Linear about the rule tickets",
                    "rules: could not ask Linear about the rule tickets: it has no team ABC",
                    "rules: could not ask Linear about the rule tickets: more issues than the engine reads",
                    "rules: could not file a ticket for the category naming: Invalid scope: write required",
                )
            server.createError = null
            file() shouldBe listOf("ABC-101")
        }
    }

    test("an issue of another team gets no ticket file") {
        ruleTest {
            found("naming", 1, 2)
            listOf("XYZ-1", "../ABC-1").forEach { identifier ->
                server.nextIdentifier = identifier
                file().shouldBeEmpty()
                server.filed.size shouldBe 1
                server.filed.clear()
                server.usedIds.clear()
            }

            home.resolve("tickets").exists() shouldBe false
        }
    }

    test("a missing ticket file is written again while the issue waits") {
        ruleTest {
            found("naming", 1, 2)
            file()
            val text = fileOf("ABC-101").readText()
            fileOf("ABC-101").writeText("")
            file() shouldBe listOf("ABC-101")
            fileOf("ABC-101").readText() shouldBe text

            fileOf("ABC-101").deleteExisting()
            listOf("started", "canceled").forEach {
                close(it)
                file().shouldBeEmpty()
            }
            fileOf("ABC-101").exists() shouldBe false
        }
    }

    test("a ticket file with text is kept") {
        ruleTest {
            found("naming", 1, 2)
            file()
            fileOf("ABC-101").writeText("My own text")

            file() shouldBe listOf("ABC-101")

            fileOf("ABC-101").readText() shouldBe "My own text"
        }
    }

    test("a ticket file that cannot be written is tried again") {
        ruleTest {
            found("naming", 1, 2)
            val inTheWay = home.resolve("tickets/ABC-101.md.new").createDirectories()
            file().shouldBeEmpty()
            log.single() shouldStartWith "rules: could not write the file of ABC-101: "

            inTheWay.deleteExisting()
            file() shouldBe listOf("ABC-101")

            server.filed.size shouldBe 1
        }
    }
})
