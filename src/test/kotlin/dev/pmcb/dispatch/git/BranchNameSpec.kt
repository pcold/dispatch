package dev.pmcb.dispatch.git

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class BranchNameSpec : FunSpec({
    fun nameFor(text: String) = branchName("dispatch", "ABC-1", text)

    test("a branch has the prefix and the ticket and the title") {
        branchName("team/bot", "ABC-12", "Fix the thing 1\nMore") shouldBe "team/bot/abc-12-fix-the-thing-1"
    }

    test("the title is the first line that is not blank") {
        nameFor("\n \t\nFix it\nMore") shouldBe "dispatch/abc-1-fix-it"
    }

    test("each run of other characters in a title becomes one dash") {
        nameFor("  --Fix: \"it\" \$(now)/../*! ") shouldBe "dispatch/abc-1-fix-it-now"
    }

    test("a title with Windows line ends has no dash at its end") {
        nameFor("Fix it\r\nMore\r\n") shouldBe "dispatch/abc-1-fix-it"
    }

    test("a long title is cut to 40 characters without a dash at the end") {
        nameFor("a".repeat(39) + " bcd") shouldBe "dispatch/abc-1-" + "a".repeat(39)
        nameFor("a".repeat(50)) shouldBe "dispatch/abc-1-" + "a".repeat(40)
    }

    listOf("\n \n", "日本語", "\u212A", "***", "\r\nFix it").forEach { text ->
        test("a title without ASCII letters or digits becomes ticket: ${text.map { it.code }}") {
            nameFor(text) shouldBe "dispatch/abc-1-ticket"
        }
    }
})
