package dev.pmcb.dispatch.github

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

private const val MARK = "<!-- claude-review -->"
private const val HEAD_LINE = "<!-- claude-review-head: $HEAD $FIX eA== 0 -->"
private const val VERDICT = "**Verdict: BLOCK** at `0123456`"

private fun summaryOf(vararg bodies: String) =
    pullRequest("comments" to nodes(*bodies.map { review(it, "issuecomment-1") }.toTypedArray())).ciSummary

private fun summary(vararg lines: String) = summaryOf((listOf(MARK, HEAD_LINE) + lines).joinToString("\n"))

class CiSummarySpec : FunSpec({
    test("the summary has the head, the number and the DEFECT count of the last review") {
        val lines = arrayOf("<!-- claude-review-history: 3 1 x -->", VERDICT, "", "- DEFECT: 2", "- NIT: 4")
        val expected = CiSummary(HEAD, number = 3, defects = 2, isMarkedRepeated = false, isFinished = true)
        summary(*lines) shouldBe expected
        summaryOf((listOf(MARK, HEAD_LINE) + lines).joinToString("\r\n")) shouldBe expected
    }

    test("a pull request without a summary of a reviewed head has none") {
        summaryOf().shouldBeNull()
        listOf("", MARK, "x\n$MARK\n$HEAD_LINE", "$MARK\n<!-- claude-review-head: 0123456 x -->", "$MARK\n $HEAD_LINE")
            .forEach { withClue(it) { summaryOf(it).shouldBeNull() } }
        pullRequest("comments" to nodes(comment("$MARK\n$HEAD_LINE"))).ciSummary.shouldBeNull()
    }

    test("only the first summary and its first history line count") {
        val history = "<!-- claude-review-history: 2 1 x -->\n<!-- claude-review-history: 9 1 repeated-defect -->"
        val first = summaryOf("$MARK\n$HEAD_LINE\n$history", "$MARK\n$HEAD_LINE\n<!-- claude-review-history: 7 1 x -->")
        first?.number shouldBe 2
        first?.isMarkedRepeated shouldBe false
    }

    test("a review without a readable number is the first") {
        listOf("", "<!-- claude-review-history: x 1 -->", "<!-- claude-review-history:  -->", "text").forEach {
            withClue(it) { summary(it)?.number shouldBe 1 }
        }
    }

    test("a number that is too large is not a small one") {
        val summary = summary("<!-- claude-review-history: 99999999999 1 x -->", "- DEFECT: 99999999999")
        summary?.number shouldBe Int.MAX_VALUE
        summary?.defects shouldBe Int.MAX_VALUE
    }

    test("only the last word of the history marks a repeated DEFECT") {
        val marks =
            mapOf(
                "<!-- claude-review-history: 2 1 x repeated-defect -->" to true,
                "<!-- claude-review-history: 2 repeated-defect -->" to true,
                "<!-- claude-review-history: 2 repeated-defect x -->" to false,
                "<!-- claude-review-history: 2 1 no-repeated-defect -->" to false,
                "repeated-defect -->" to false,
            )
        marks.forEach { (line, isMarked) -> withClue(line) { summary(line)?.isMarkedRepeated shouldBe isMarked } }
    }

    test("the last DEFECT count wins and none is zero") {
        summary("- DEFECT: 3", "- DEFECT: 1")?.defects shouldBe 1
        listOf("", "- DEFECT: ", "- DEFECT: x", " - DEFECT: 2", "- DEFECTS: 2", "- NIT: 2", "- DEFECT: 2 x").forEach {
            withClue(it) { summary(it)?.defects shouldBe 0 }
        }
    }

    test("a review is finished only if the last verdict is at its head") {
        val lines =
            mapOf(
                VERDICT to true,
                "**Verdict: CLEAN** at `$HEAD`" to true,
                "" to false,
                "**Review running** at `0123456`" to false,
                "**Verdict: BLOCK** at `aaaaaaa`" to false,
                "$VERDICT\n**Verdict: BLOCK** at `aaaaaaa`" to false,
                "**Verdict: BLOCK** at `012345`" to false,
                "x $VERDICT" to false,
            )
        lines.forEach { (line, isFinished) -> withClue(line) { summary(line)?.isFinished shouldBe isFinished } }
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
