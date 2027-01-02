package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings

private const val SCRIPT = "\"\$DISPATCH_ENGINE/self-review.sh\""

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

internal fun selfReviewOffer(settings: Settings): String {
    if (settings[Setting.LOCAL_REVIEW] != null) return ""
    return if (settings[Setting.HIGH_RISK_PATHS].isEmpty()) reviewOffer else reviewOffer + interrogateOffer
}

private val reviewOffer =
    """
    If you review the diff yourself before a push, commit first, and then only run $SCRIPT. It can
    take 25 minutes, so run it in the background and wait for it. It allows one review before each push, and a second one only
    if the first found something that blocks and your fix changed the diff. If it refuses, go on without another review.


    """.trimIndent()

private val interrogateOffer =
    """
    If the diff is high-risk, you can run $SCRIPT interrogate in the background before the push. This
    is a review by several models. It counts as one review, and the script refuses it if the diff is not high-risk.


    """.trimIndent()
