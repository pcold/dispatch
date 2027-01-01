package dev.pmcb.dispatch.github

internal sealed interface Answer<out T> {
    data class Known<out T>(val value: T) : Answer<T>

    data class Missing(val reason: String) : Answer<Nothing>
}

internal inline fun <T, R> Answer<T>.flatMap(transform: (T) -> Answer<R>): Answer<R> =
    when (this) {
        is Answer.Known -> transform(value)
        is Answer.Missing -> this
    }

internal inline fun <T, R> Answer<T>.map(transform: (T) -> R): Answer<R> = flatMap { Answer.Known(transform(it)) }

internal inline fun <T : Any, R> Answer<T?>.ifPresent(transform: (T) -> Answer<R?>): Answer<R?> =
    flatMap { if (it == null) Answer.Known(null) else transform(it) }

internal fun <T> Answer<T>.orNull(): T? = (this as? Answer.Known)?.value
