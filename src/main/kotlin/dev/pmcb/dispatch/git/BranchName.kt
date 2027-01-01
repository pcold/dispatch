package dev.pmcb.dispatch.git

private const val SLUG_LENGTH = 40
private val otherCharacters = Regex("[^A-Za-z0-9]+")

internal fun keyOf(ticket: String): String = ticket.lowercase()

internal fun branchName(prefix: String, ticket: String, text: String): String {
    val title = text.split('\n').find { line -> line.any { it != ' ' && it != '\t' } }.orEmpty()
    val words = otherCharacters.replace(title, "-").lowercase()
    val slug = words.removePrefix("-").take(SLUG_LENGTH).removeSuffix("-").ifEmpty { "ticket" }
    return "$prefix/${keyOf(ticket)}-$slug"
}
