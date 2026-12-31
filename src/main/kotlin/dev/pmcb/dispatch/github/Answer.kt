package dev.pmcb.dispatch.github

internal sealed interface Answer<out T> {
    data class Known<out T>(val value: T) : Answer<T>

    data class Missing(val reason: String) : Answer<Nothing>
}
