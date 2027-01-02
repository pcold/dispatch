package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.decide.SessionAction.MarkDone
import dev.pmcb.dispatch.observed.ticketId

internal const val REVIEW_CAP = "review-cap"
internal const val AWAITING_HUMAN = "awaiting-human"
internal const val BLOCKED_BY = "blocked-by:"
internal const val BLOCKER_CANCELED = "blocker-canceled:"
private const val SEPARATORS = "(?:[\\s:,;]|\\.(?=\\s|\\z))*+"
private val codes = RoutineQuestion.entries.joinToString("|") { it.code }
private val resultLine = Regex("^\\s*DISPATCH_RESULT:\\s*")
private val readyFormat = Regex("ready ([0-9]+) ([0-9a-f]{40})")
private val ruleFormat =
    Regex(
        "(?i)^(?:parked|stuck)[\\s:.]+" +
            "($REVIEW_CAP|size-limit|nit-hold|$codes|" +
            "$AWAITING_HUMAN|$BLOCKED_BY\\s*([a-z0-9]+-[0-9]+))\\.?(?:[\\s,;:]|\\z)",
    )
private val otherPark = Regex("(?i)^parked(?:[^a-z0-9]|\\z)")
private val status = Regex("(?i)^(?:parked|stuck)$SEPARATORS")
private val humanRule = Regex("(?i)^[\\s:.]*$AWAITING_HUMAN\\.?(?=[\\s,;:]|\\z)$SEPARATORS")

internal fun resultIn(output: String): String =
    output.split('\n').findLast(resultLine::containsMatchIn)?.replaceFirst(resultLine, "").orEmpty()

internal fun readyIn(result: String): MarkDone? {
    val (number, head) = readyFormat.matchEntire(result)?.destructured ?: return null
    return number.toIntOrNull()?.let { MarkDone(it, head) }
}

internal fun ruleIn(result: String, team: String): String? {
    val (rule, blocker) = ruleFormat.find(result)?.destructured ?: return otherRuleIn(result)
    if (blocker.isEmpty()) return rule.lowercase()
    return ticketId(blocker, team)?.let { "$BLOCKED_BY$it" } ?: otherRuleIn(result)
}

internal fun routineIn(result: String, team: String): RoutineQuestion? {
    val rule = ruleIn(result, team)
    val code = if (rule == AWAITING_HUMAN) questionIn(result).trim().removeSuffix(".") else rule
    return RoutineQuestion.entries.find { it.code.equals(code, ignoreCase = true) }
}

internal fun questionIn(result: String): String = result.replaceFirst(status, "").replaceFirst(humanRule, "")

private fun otherRuleIn(result: String): String? = AWAITING_HUMAN.takeIf { otherPark.containsMatchIn(result) }
