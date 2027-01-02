package dev.pmcb.dispatch.github

internal sealed interface CategoryTag {
    val tag: String
}

internal data class UnknownCategory(override val tag: String) : CategoryTag

internal sealed interface Category : CategoryTag {
    companion object {
        val entries: List<Category> = DefectCategory.entries + NitCategory.entries
        private val byTag = entries.associateBy { it.tag }

        fun parse(tag: String): CategoryTag = byTag[tag] ?: UnknownCategory(tag)
    }
}

internal enum class DefectCategory(override val tag: String) : Category {
    LOGIC_ERROR("logic-error"),
    PARSING_EDGE_CASE("parsing-edge-case"),
    CONFIG_DEFAULT("config-default"),
    MISSING_TEST("missing-test"),
    CONCURRENCY("concurrency"),
    ERROR_HANDLING("error-handling"),
    SECURITY("security"),
    COMPATIBILITY("compatibility"),
    DOCS_MISMATCH("docs-mismatch"),
    RULE_VIOLATION("rule-violation"),
}

internal enum class NitCategory(override val tag: String) : Category {
    NAMING("naming"),
    STYLE("style"),
    DOCS("docs"),
    TESTS("tests"),
    CLARITY("clarity"),
    OTHER("other"),
}
