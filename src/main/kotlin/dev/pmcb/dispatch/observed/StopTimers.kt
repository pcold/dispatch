package dev.pmcb.dispatch.observed

import kotlinx.serialization.Serializable
import kotlin.time.Duration

@Serializable
internal data class Timer(val value: String, val since: Duration) {
    fun hasReached(limit: Duration, now: Duration): Boolean = now - since >= limit
}

@Serializable
internal data class StopTimers(val budget: Timer? = null, val output: Timer? = null, val commit: Timer? = null)

internal fun Timer?.seeing(value: String, now: Duration): Timer =
    if (this == null || this.value != value || now < since) Timer(value, now) else this
