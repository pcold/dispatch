package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.decide.PullRequestDecision.Act
import dev.pmcb.dispatch.github.HEAD
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlin.io.path.Path
import kotlin.io.path.readText

private const val COLUMNS = 6
private const val DETAIL = "a & <pr> \$1 <detail>"
private val readmeRows =
    Path("README.md").readText().substringAfter("<!-- PR_ACTIONS start").substringBefore("<!-- PR_ACTIONS end -->")
        .lines().filter { it.startsWith("| ") }.drop(2)
private val documented = readmeRows.map { row -> row.removeSurrounding("| ", " |").split(" | ", limit = COLUMNS) }

private fun cell(values: Collection<String>?) = values?.joinToString(", ") { "`$it`" } ?: "any"

private fun PullRequestRow.toMarkdown(): String {
    val conditions =
        listOf(
            cell(tickets.map { it.text }),
            cell(pulls.map { it.text }),
            cell(check?.let { listOf(it.text) }),
            cell(listOf(merge).filter { it != "*" }.ifEmpty { null }),
            cell(listOf(action.text)),
        )
    return (conditions + reason.takeIf { it.isNotEmpty() }?.let { "`$it`" }.orEmpty()).joinToString(" | ", "| ", " |")
}

private fun accepts(cell: String, value: String) =
    cell == "any" || value in cell.split(", ").map { it.removeSurrounding("`") }

private fun acceptsMerge(cell: String, value: String) =
    cell == "any" ||
        Regex(cell.removeSurrounding("`").split('*').joinToString(".*", transform = Regex::escape)).matches(value)

private val merges =
    listOf("CLEAN", "BLOCKED").flatMap { status ->
        listOf("MERGEABLE", "UNKNOWN", "CONFLICTING", "CONFLICTING/again", "CONFLICTING/capped").map { "$status/$it" }
    } + "-"

class PullRequestActionSpec : FunSpec({
    test("the README shows the typed table") {
        pullRequestTable.map { it.toMarkdown() } shouldContainExactly readmeRows
    }

    test("the first row of the README that matches decides every combination") {
        for (ticket in TicketColumn.entries) {
            for (pull in PullRequestColumn.entries) {
                for (check in PullRequestCheck.entries + null) {
                    for (merge in merges) {
                        val key = listOf(ticket.text, pull.text, check?.text ?: "-", merge)
                        val row =
                            documented.find { (tickets, pulls, checks, states) ->
                                accepts(tickets, key[0]) && accepts(pulls, key[1]) && accepts(checks, key[2]) &&
                                    acceptsMerge(states, key[3])
                            }
                        val act = actFor(PullRequestKey(ticket, pull, check, merge), 7, HEAD, "x")
                        withClue(key) {
                            act.action.text shouldBe (row?.get(4)?.removeSurrounding("`") ?: "leave")
                            act.undeclared shouldBe
                                "undeclared pull request action: ${key.joinToString(" ")}".takeIf { row == null }
                        }
                    }
                }
            }
        }
    }

    test("every row can decide") {
        val used =
            TicketColumn.entries.flatMap { ticket ->
                PullRequestColumn.entries.flatMap { pull ->
                    (PullRequestCheck.entries + null).flatMap { check ->
                        merges.mapNotNull { merge ->
                            pullRequestTable.find { it.matches(PullRequestKey(ticket, pull, check, merge)) }
                        }
                    }
                }
            }
        pullRequestTable.filterNot { row -> used.any { it === row } } shouldBe emptyList()
    }

    test("an undeclared combination changes nothing and is reported") {
        val key = PullRequestKey(TicketColumn.PARKING, PullRequestColumn.READY, PullRequestCheck.PASS)
        actFor(key, 7, HEAD, "x") shouldBe
            Act(PullRequestAction.LEAVE, "", undeclared = "undeclared pull request action: parking ready pass -")
    }

    test("the reason names the pull request and the head and keeps the detail as it is") {
        fun reason(check: PullRequestCheck) =
            actFor(PullRequestKey(TicketColumn.DONE, PullRequestColumn.DRAFT, check), 7, HEAD, DETAIL).reason
        reason(PullRequestCheck.OTHER_HEAD) shouldBe "the head is $DETAIL, not the reported $HEAD"
        reason(PullRequestCheck.FAILED) shouldBe "failed checks: $DETAIL"
        reason(PullRequestCheck.UNKNOWN) shouldBe "could not read the checks of PR #7"
    }
})
