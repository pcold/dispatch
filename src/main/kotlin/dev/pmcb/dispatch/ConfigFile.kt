package dev.pmcb.dispatch

internal typealias Values = Map<String, String>

private val ignoredLine = Regex("\\s*(#.*)?", RegexOption.DOT_MATCHES_ALL)
private val bareValue = Regex("[A-Za-z0-9_./:@%+,-]*")
private val quotedPart = Regex("""\\[n\\$"`]|\$\w+|[^\\$"`]+|.""")
private val variables = setOf("HOME", "REPO_DIR", "DISPATCH_HOME")

internal fun loadKeys(file: String, text: String, keys: Set<String>, known: Values): Values =
    text.split('\n').foldIndexed(known) { index, values, line ->
        val key = line.substringBefore('=', missingDelimiterValue = "")
        val place = "config: $file line ${index + 1}"
        if (ignoredLine.matches(line)) return@foldIndexed values
        if (key.isEmpty() || key.any { it !in 'A'..'Z' && it != '_' }) refuse("$place is not KEY=value")
        if (key !in keys) refuse("$place cannot set $key")
        val value = parseValue(line.substringAfter('='), values)
        values + (key to (value ?: refuse("$place: cannot read the value of $key. See \"File format\" in the README")))
    }

private fun parseValue(text: String, values: Values): String? =
    when {
        text.isQuotedWith('\'') -> text.drop(1).dropLast(1).takeUnless { '\'' in it }
        text.isQuotedWith('"') -> parseDoubleQuoted(text.drop(1).dropLast(1), values)
        else -> text.takeIf(bareValue::matches)
    }

private fun String.isQuotedWith(quote: Char) = length > 1 && startsWith(quote) && endsWith(quote)

private fun parseDoubleQuoted(text: String, values: Values): String? {
    val parts = quotedPart.findAll(text).map { parsePart(it.value, values) }.toList()
    return if (null in parts) null else parts.joinToString("")
}

private fun parsePart(part: String, values: Values): String? =
    when {
        part == "\\n" -> "\n"
        part.length > 1 && part.startsWith('\\') -> part.drop(1)
        part.startsWith('$') -> values[part.drop(1)].takeIf { part.drop(1) in variables }?.ifEmpty { null }
        else -> part.takeUnless { it in setOf("\\", "\"", "`") }
    }
