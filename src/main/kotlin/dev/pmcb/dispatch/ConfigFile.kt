package dev.pmcb.dispatch

private val ignoredLine = Regex("\\s*(#.*)?", RegexOption.DOT_MATCHES_ALL)
private val bareValue = Regex("[A-Za-z0-9_./:@%+,-]*")
private val quotedPart = Regex("""\\[n\\$"`]|\$\w+|[^\\$"`]+|.""")
private val variables = listOf(Setting.HOME, Setting.REPO_DIR, Setting.DISPATCH_HOME)

internal fun loadSettings(file: String, text: String, allowed: List<Setting<*>>, known: Settings): Settings =
    text.split('\n').foldIndexed(known) { index, settings, line ->
        val key = line.substringBefore('=', missingDelimiterValue = "")
        val place = "config: $file line ${index + 1}"
        if (ignoredLine.matches(line)) return@foldIndexed settings
        if (key.isEmpty() || key.any { it !in 'A'..'Z' && it != '_' }) refuse("$place is not KEY=value")
        val setting = allowed.find { it.name == key } ?: refuse("$place cannot set $key")
        val value =
            parseValue(line.substringAfter('='), settings)
                ?: refuse("$place: cannot read the value of $key. See \"File format\" in the README")
        settings + (setting to value)
    }

private fun parseValue(text: String, settings: Settings): String? =
    when {
        text.isQuotedWith('\'') -> text.drop(1).dropLast(1).takeUnless { '\'' in it }
        text.isQuotedWith('"') -> parseDoubleQuoted(text.drop(1).dropLast(1), settings)
        else -> text.takeIf(bareValue::matches)
    }

private fun String.isQuotedWith(quote: Char) = length > 1 && startsWith(quote) && endsWith(quote)

private fun parseDoubleQuoted(text: String, settings: Settings): String? {
    val parts = quotedPart.findAll(text).map { parsePart(it.value, settings) }.toList()
    return if (null in parts) null else parts.joinToString("")
}

private fun parsePart(part: String, settings: Settings): String? =
    when {
        part == "\\n" -> "\n"
        part.length > 1 && part.startsWith('\\') -> part.drop(1)
        part.startsWith('$') -> variables.find { it.name == part.drop(1) }?.let(settings::textOf)?.ifEmpty { null }
        else -> part.takeUnless { it in setOf("\\", "\"", "`") }
    }
