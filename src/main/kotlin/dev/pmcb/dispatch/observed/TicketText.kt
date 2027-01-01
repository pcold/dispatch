package dev.pmcb.dispatch.observed

private const val BLANKS = " \t\n\u000B\u000C\r"
private val marker = Regex("\\G(?:[-+>#\\s]++|[0-9]++[.)])")
private val label = Regex("(?i)blocked\\s+by\\s*:\\s*")
private val emphasis = Regex("[*_\\[\\]\r]")
private val innerParentheses = Regex("\\([^()]*+\\)")
private val noBlocker = setOf("none", "nothing", "-")

internal data class TicketText(val raw: String, val blockers: List<Blocker>)

internal data class Blocker(val text: String, val ticket: String?)

internal fun ticketId(text: String, team: String): String? =
    Regex("(?i)\\s*(?:$team-)?([1-9][0-9]*)\\s*").matchEntire(text)?.let { "$team-${it.groupValues.last()}" }

internal fun isTicket(text: String, team: String): Boolean = ticketId(text, team) == text

internal fun blockersOf(text: String, team: String): List<Blocker> =
    text.splitToSequence('\n').mapNotNull(::blockerLine)
        .flatMap { it.splitToSequence(',') }
        .map { Blocker(it.lowercase(), ticketId(it, team)) }
        .filterNot { it.text in noBlocker }
        .toList()

private fun blockerLine(line: String): String? {
    val plain = emphasis.replace(line, " ")
    val start = marker.findAll(plain).lastOrNull()?.range?.last ?: -1
    val items = label.matchAt(plain, start + 1)?.let { plain.substring(it.range.last + 1) } ?: return null
    return withoutParentheses(items, " ").trimEnd { it in "$BLANKS.,;" }.replace(';', ',')
}

internal tailrec fun withoutParentheses(text: String, replacement: String): String {
    val shorter = innerParentheses.replace(text, replacement)
    return if (shorter == text) text else withoutParentheses(shorter, replacement)
}
