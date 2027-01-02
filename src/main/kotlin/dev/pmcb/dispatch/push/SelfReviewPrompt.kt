package dev.pmcb.dispatch.push

internal fun selfReviewPrompt(range: String, contract: String, blockingLabels: List<String>): String {
    val labels = blockingLabels.joinToString(", ").ifEmpty { "none" }
    return """
        Review the whole diff "git diff $range" of this repository, as its CI review does. Follow $contract if that
        file exists. Read the code around a line before you report it. Do not change the branch or its files, and never push.

        Start each finding with its place and its severity, such as "src/a.sh:12 **DEFECT**". These severities block:
        $labels. A preference that no rule covers is a **NIT**, which does not block.

        End your final message with one line, exactly one of:
        SELF_REVIEW: blocking
        SELF_REVIEW: clean
        Use blocking if at least one finding has a severity that blocks. Use clean if there are only NITs or no findings.

        """.trimIndent()
}
