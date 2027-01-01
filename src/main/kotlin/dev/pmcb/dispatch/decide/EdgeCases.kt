package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.orNull

private val heading = Regex("(?i)edge +cases")
private val reason = Regex("^None: *[^ ]")
private val tableSteps = mapOf("table" to 1, "/table" to -1)
private val testColumn = Regex("(?i)tests?")

private data class Element(val tag: String, val after: String, val depth: Int)

private data class TableRow(val text: String, val tests: List<String>)

internal fun edgeCaseCheck(html: String, added: Answer<String>?): Readiness? {
    val sections =
        elementsIn(html).startingAt("h1", "h2").filter { it.tag() == "h2" && heading.matches(it.upTo("/h2")) }
    val rows = sections.flatMap { it.startingAt("table", depth = 1) }.flatMap(::rowsIn)
    val unnamed = rows.firstOrNull { it.tests.isEmpty() }
    val problem =
        when {
            sections.isEmpty() -> "the description has no heading \"## Edge cases\""
            unnamed != null -> "no test in backticks in the row ${unnamed.text} |"
            rows.isEmpty() && sections.none(::hasReason) ->
                "no table with rows and a column \"Test\" under \"## Edge cases\""
            else -> added?.orNull()?.let { lackIn(it, rows.flatMap(TableRow::tests)) }
        }
    val passed = if (added is Answer.Missing) PullRequestCheck.EDGE_CASES_UNKNOWN else PullRequestCheck.PASS
    return problem?.let { Readiness(PullRequestCheck.EDGE_CASES, it) } ?: added?.let { Readiness(passed) }
}

private fun lackIn(added: String, tests: List<String>): String? =
    tests.filterNot { Regex("""(?<!\w)${Regex.escape(it)}(?!\w)""") in added }.ifEmpty { null }
        ?.let { "the pull request adds no line with ${it.joinToString()}" }

private fun elementsIn(html: String): List<Element> =
    html.split('<').runningFold(Element("", "", 0)) { last, part ->
        val tag = part.takeWhile { it in 'a'..'z' || it in '0'..'9' || it == '/' }
        Element(tag, part.substringAfter('>'), maxOf(0, last.depth + (tableSteps[tag] ?: 0)))
    }

private fun rowsIn(table: List<Element>): List<TableRow> {
    val rows = table.takeWhile { it.depth > 0 }.startingAt("tr", depth = 1).map { it.startingAt("th", "td", depth = 1) }
    val columns = rows.map { row -> row.indexOfFirst { it.tag() == "th" && testColumn.matches(it.upTo("/th")) } }
    val column = columns.firstOrNull { it >= 0 } ?: return emptyList()
    return rows.drop(columns.indexOf(column) + 1).map { row ->
        val names = row.getOrNull(column).orEmpty().startingAt("code", depth = null).map { it.upTo("/code") }
        val text = row.joinToString(" ") { "| ${it.upTo("")}" }.replace(Regex(" +"), " ").trim()
        TableRow(text, names.filter { it.isNotEmpty() })
    }
}

private fun hasReason(section: List<Element>): Boolean =
    section.filter { it.depth == 0 }.startingAt("p", "br", "li", "/p")
        .zipWithNext().any { (line, next) -> next.tag() in setOf("br", "/p") && reason in line.upTo("") }

private fun List<Element>.startingAt(vararg tags: String, depth: Int? = 0): List<List<Element>> =
    mapIndexedNotNull { index, one -> index.takeIf { one.tag in tags && (depth == null || depth == one.depth) } }
        .plus(size).zipWithNext(::subList)

private fun List<Element>.tag(): String? = firstOrNull()?.tag

private fun List<Element>.upTo(end: String): String =
    takeWhile { it.tag != end }.joinToString("") { it.after }.replace(controlCharacter, " ").replace("&lt;", "<")
        .replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&").trim(' ')
