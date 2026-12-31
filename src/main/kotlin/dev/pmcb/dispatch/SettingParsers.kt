package dev.pmcb.dispatch

import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal typealias Parser<T> = (name: String, text: String) -> T

private val asPositive = wholeNumber("[1-9][0-9]*", "must be a positive integer")

internal fun <T> matching(
    pattern: String,
    demand: String,
    place: String = "config: ",
    convert: (String) -> T,
): Parser<T> {
    val regex = Regex(pattern)
    return { name, text -> if (regex.matches(text)) convert(text) else refuse("$place$name $demand") }
}

internal fun wholeNumber(pattern: String, demand: String): Parser<Long> {
    val regex = Regex(pattern)
    return { name, text -> text.takeIf(regex::matches)?.toLongOrNull() ?: refuse("config: $name $demand") }
}

internal fun positive(name: String, text: String): Long = asPositive(name, text)

internal fun positiveSeconds(name: String, text: String): Duration = positive(name, text).seconds

internal fun absolutePath(name: String, text: String): Path =
    if (text.startsWith("/")) Path.of(text) else refuse("config: $name must be an absolute path")

internal val anyText: Parser<String> = { _, text -> text }

internal fun partsBetween(separator: String): Parser<List<String>> {
    val regex = Regex(separator)
    return { _, text -> text.split(regex).filter { it.isNotEmpty() } }
}
