package dev.pmcb.dispatch.observed

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

class TicketTextSpec : FunSpec({
    fun idOf(text: String) = ticketId(text, "ABC")

    fun blockers(text: String) = blockersOf(text, "ABC")

    fun tickets(text: String) = blockers(text).map { it.ticket }

    fun unreadable(text: String) = Blocker(text, null)

    test("a ticket is its number with or without the team in any case") {
        listOf("ABC-12", "abc-12", "12", " \tabc-12\r").map(::idOf).toSet() shouldBe setOf("ABC-12")
    }

    test("a text that is not exactly one ticket of the team has no ticket") {
        listOf("", " ", "ABC-", "0", "012", "XYZ-9", "1 2", "1_2", "ABC-ABC-1", "ABC 1", "-1", "ABC-12\uFFFDx", "١")
            .forEach { idOf(it).shouldBeNull() }
    }

    test("only ASCII letters match a team in another case") {
        ticketId("\u017F-1", "S").shouldBeNull()
        ticketId("s-1", "S") shouldBe "S-1"
    }

    test("a text without a blocker line has no blockers") {
        listOf("", "\n", "Fix the thing\n\nText\n", "This was Blocked by: ABC-1", "Blocked by ABC-1", "Unblocked by: 1")
            .forEach { blockers(it).shouldBeEmpty() }
    }

    test("none and nothing and a dash are no blockers") {
        listOf("none", "None.", "NOTHING", "-", "none (yet)").forEach { blockers("Blocked by: $it").shouldBeEmpty() }
    }

    test("a blocker line can have list markers and emphasis and links and nested parentheses") {
        tickets("x\n\n- **Blocked by:** ABC-1 (first (part)), [ABC-4](https://example.com/ABC-4).\r\n")
            .shouldContainExactly("ABC-1", "ABC-4")
        listOf("> __Blocked By__ : 7", "2) blocked\tby:7", "# 1. * BLOCKED  BY: abc-7;", "+ [Blocked by]: ABC-7 .")
            .forEach { tickets(it).shouldContainExactly("ABC-7") }
    }

    test("commas and semicolons separate blockers and every line counts") {
        tickets("Blocked by: 1, 2; 3\ntext\nBlocked by: 4").shouldContainExactly("ABC-1", "ABC-2", "ABC-3", "ABC-4")
    }

    test("an empty blocker line blocks") {
        listOf("Blocked by:", "Blocked by: \r\n", "Blocked  by: (to be decided)")
            .forEach { blockers(it).shouldContainExactly(unreadable("")) }
        tickets("Blocked by: 1,,2").shouldContainExactly("ABC-1", null, "ABC-2")
    }

    test("an item that is not one ticket blocks with its text in lower case") {
        blockers("2) Blocked by: the API work").shouldContainExactly(unreadable("the api work"))
        blockers("Blocked by: ABC-9 and ABC-8").shouldContainExactly(unreadable("abc-9 and abc-8"))
        blockers("Blocked by: ABC-1, none").shouldContainExactly(Blocker("abc-1", "ABC-1"), unreadable(" none"))
        listOf("XYZ-1", "ABC-1 2", "1_2", "1(x)2", "1 (x", "ABC-12\uFFFDx")
            .forEach { tickets("Blocked by: $it").shouldContainExactly(null) }
    }

    test("very long runs of markers and parentheses are read") {
        val many = 50_000
        tickets("-".repeat(many) + "1. ".repeat(many) + "Blocked by: 1").shouldContainExactly("ABC-1")
        tickets("Blocked by: 1 " + "(x)".repeat(many)).shouldContainExactly("ABC-1")
        blockers("-".repeat(many)).shouldBeEmpty()
    }
})
