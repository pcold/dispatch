package dev.pmcb.dispatch.github

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

private const val MARK = "<!-- claude-review -->"
private const val HEAD_LINE = "<!-- claude-review-head: $HEAD $FIX eA== 0 -->"
private const val UNREADABLE = "the summary of the review cannot be read: https://github.com/o/r/pull/7#issuecomment-1"
private const val VERDICT = "**Verdict: BLOCK** at `0123456`"

private fun summaryOf(vararg bodies: String) =
    pullRequest("comments" to nodes(*bodies.map { review(it, "issuecomment-1") }.toTypedArray())).ciSummary

private fun summary(vararg lines: String) = summaryOf((listOf(MARK, HEAD_LINE) + lines).joinToString("\n"))

class CiSummarySpec : FunSpec({
    test("the summary has the head, the number and the DEFECT count of the last review") {
        val lines = arrayOf("<!-- claude-review-history: 3 2 x -->", VERDICT, "", "- DEFECT: 2", "- NIT: 4")
        val anchor = CommentAnchor("issuecomment-1")
        val expected = CiSummary(anchor, HEAD, number = 3, defects = 2, isMarkedRepeated = false)
        summary(*lines).known() shouldBe expected
        summaryOf((listOf(MARK, HEAD_LINE) + lines).joinToString("\r\n")).known() shouldBe expected
    }

    test("a pull request without a summary of a review has none") {
        summaryOf().known().shouldBeNull()
        listOf("", MARK, "x\n$MARK\n$HEAD_LINE").forEach { withClue(it) { summaryOf(it).known().shouldBeNull() } }
        pullRequest("comments" to nodes(comment("$MARK\n$HEAD_LINE"))).ciSummary.known().shouldBeNull()
    }

    test("a summary without a readable head is no answer") {
        listOf("<!-- claude-review-head: 0123456 x -->", " $HEAD_LINE", VERDICT).forEach {
            withClue(it) { summaryOf("$MARK\n$it\n- DEFECT: 1").missing() shouldBe UNREADABLE }
        }
    }

    test("only the first summary and its first history line count") {
        val history = "<!-- claude-review-history: 2 1 x -->\n<!-- claude-review-history: 9 1 repeated-defect -->"
        val second = "$MARK\n$HEAD_LINE\n<!-- claude-review-history: 7 1 x -->"
        val first = summaryOf("$MARK\n$HEAD_LINE\n$history", second).known()
        first?.number shouldBe 2
        first?.isMarkedRepeated shouldBe false
    }

    test("a review without a readable number is the first") {
        listOf("", "text", " <!-- claude-review-history: 3 1 x -->").forEach {
            withClue(it) { summary(it, "- DEFECT: 2").known()?.run { number to defects } shouldBe (1 to 2) }
        }
    }

    test("a history line that cannot be read is no answer") {
        listOf("", "x 1 x", "2 x", "2 repeated-defect", "99999999999 1 x", "1 99999999999 x").forEach {
            withClue(it) { summary("<!-- claude-review-history: $it -->", "- DEFECT: 2").missing() shouldBe UNREADABLE }
        }
    }

    test("only the last word of the history marks a repeated DEFECT") {
        val marks =
            mapOf(
                "<!-- claude-review-history: 2 1 x repeated-defect -->" to true,
                "<!-- claude-review-history: 2 1 repeated-defect -->" to true,
                "<!-- claude-review-history: 2 1 repeated-defect x -->" to false,
                "<!-- claude-review-history: 2 1 no-repeated-defect -->" to false,
                "repeated-defect -->" to false,
            )
        marks.forEach { (line, isMarked) ->
            withClue(line) { summary(line, "- DEFECT: 1").known()?.isMarkedRepeated shouldBe isMarked }
        }
    }

    test("the last DEFECT count wins and none is no answer") {
        summary("- DEFECT: 3", "- DEFECT: 1").known()?.defects shouldBe 1
        listOf("", "- DEFECT: ", "- DEFECT: x", " - DEFECT: 2", "- NIT: 2", "- DEFECT: 2 x", "- DEFECT: 9999999999")
            .forEach { withClue(it) { summary(it).missing() shouldBe UNREADABLE } }
    }

    test("the DEFECT comments have the place of their thread or the one that the review wrote") {
        val pull =
            pullRequest(
                "reviewThreads" to
                    nodes(
                        thread(review("**DEFECT** One.", "discussion_r1"), resolved = true),
                        thread(review("`b c.sh:9` **DEFECT** [naming] Two.", "discussion_r2")),
                        thread(review("**DEFECT** Three.", "discussion_r3"), line = null, original = null),
                        thread(review("**NIT** No.", "discussion_r4")),
                        thread(comment("**DEFECT** By a person.", "discussion_r5")),
                        thread(first = null),
                    ),
                "comments" to
                    nodes(
                        review("**DEFECT** Four.", "issuecomment-1"),
                        review("A **DEFECT** in a text.", "issuecomment-2"),
                        review("`d.sh:3` **DEFECT** Five.", "issuecomment-3"),
                    ),
            )
        pull.defectComments.shouldContainExactly(
            DefectComment("a.sh:5", link("discussion_r1"), "**DEFECT** One."),
            DefectComment("a.sh:5", link("discussion_r2"), "`b c.sh:9` **DEFECT** [naming] Two."),
            DefectComment("a.sh", link("discussion_r3"), "**DEFECT** Three."),
            DefectComment(null, link("issuecomment-1"), "**DEFECT** Four."),
            DefectComment("d.sh:3", link("issuecomment-3"), "`d.sh:3` **DEFECT** Five."),
        )
    }
})
