package dev.pmcb.dispatch.github

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe

private const val VENDORED = "review-categories.ts"
private val vendored = checkNotNull(CategorySpec::class.java.getResource(VENDORED)).readText()
private val defects = listed("DEFECT_CATEGORIES")
private val nits = listed("NIT_CATEGORIES")

private fun listed(name: String, source: String = vendored): List<String> {
    val list = Regex("""^export const $name = \[([^]]*)] as const;$""", RegexOption.MULTILINE).find(source)
    val items = checkNotNull(list) { "$VENDORED has no $name" }.groupValues.last()
    return items.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { it.removeSurrounding("'") }
}

private fun drift(categories: List<Category>, listed: List<String>): List<String> {
    val tags = categories.map { it.tag }
    return (tags - listed.toSet()).map { "$it is only in Kotlin" } +
        (listed - tags.toSet()).map { "$it is only in pcold/actions" }
}

private fun categoryIn(text: String): CategoryTag? =
    Findings(pullRequest("comments" to nodes(review(text))), listOf("DEFECT"), defersNits = false).all.single().category

class CategorySpec : FunSpec({
    test("the enums have exactly the categories of the shared review") {
        drift(DefectCategory.entries, defects).shouldBeEmpty()
        drift(NitCategory.entries, nits).shouldBeEmpty()
        defects.size to nits.size shouldBe (10 to 6)
    }

    test("a category that only one side gains or loses is drift") {
        drift(DefectCategory.entries, defects + "new-one").shouldContainExactly("new-one is only in pcold/actions")
        drift(DefectCategory.entries, defects - "security").shouldContainExactly("security is only in Kotlin")
        drift(DefectCategory.entries - DefectCategory.SECURITY, defects)
            .shouldContainExactly("security is only in pcold/actions")
        drift(DefectCategory.entries + NitCategory.DOCS, defects).shouldContainExactly("docs is only in Kotlin")
    }

    test("a list that is missing or in another form fails the check") {
        listOf("", "export const NITS = ['docs'] as const;", "export const NIT_CATEGORIES = OTHERS;").forEach {
            shouldThrow<IllegalStateException> { listed("NIT_CATEGORIES", it) }
        }
    }

    test("each listed tag is read as its category and written back unchanged") {
        (defects + nits).forEach { tag ->
            val category = categoryIn("**DEFECT** [$tag] It is wrong.")
            (category in Category.entries) to category?.tag shouldBe (true to tag)
        }
        categoryIn("`b c.sh:9` **DEFECT** [logic-error] No.") shouldBe DefectCategory.LOGIC_ERROR
    }

    test("any other tag is unknown and keeps its text") {
        val tags = listOf("", " ", "new-one", "Docs", "logic_error", "docs, tests", "docs ", "a [b", "../docs", "é")
        tags.forEach { withClue(it) { categoryIn("**NIT** [$it] It is unclear.") shouldBe UnknownCategory(it) } }
    }

    test("a tag can end the line or the comment") {
        listOf("**NIT** [docs]", "**NIT** [docs]\nIt is unclear.", "**NIT** [docs]\r\nIt is unclear.").forEach {
            withClue(it) { categoryIn(it) shouldBe NitCategory.DOCS }
        }
    }

    test("a finding without a tag has no category") {
        val texts = listOf("It is [docs] here.", "[docs](https://x) differ.", "[docs]: no.", "[docs", "[do\ncs] No.")
        texts.forEach { withClue(it) { categoryIn("**DEFECT** $it") shouldBe null } }
    }
})
