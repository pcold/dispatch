package dev.pmcb.dispatch.events

import dev.pmcb.dispatch.Secret
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.flatMap
import dev.pmcb.dispatch.http.CutAnswerException
import dev.pmcb.dispatch.http.HttpTransport
import dev.pmcb.dispatch.http.JsonPost
import dev.pmcb.dispatch.http.NotSentException
import dev.pmcb.dispatch.state.EventBody
import dev.pmcb.dispatch.state.EventType
import dev.pmcb.dispatch.state.SentEvent
import dev.pmcb.dispatch.state.StateStore
import dev.pmcb.dispatch.state.TicketState
import dev.pmcb.dispatch.state.redacted
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.URI
import java.time.Clock
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.seconds

private const val NOTE_LENGTH = 300
private const val NO_CONNECTION = 0
private const val HMAC = "HmacSHA256"
private const val DAMAGED = "a record is damaged"
private val timeLimit = 10.seconds

internal data class TicketEvent(
    val type: EventType,
    val ticket: String,
    val key: String,
    val pull: Int? = null,
    val head: String? = null,
    val note: String = "",
) {
    val id: String get() = "$ticket-${type.label}-$key"
}

internal class WebhookTarget(private val url: URI, private val secret: Secret) {
    init {
        require(url.scheme == "https" && url.host != null) { "the webhook needs an https URL with a host" }
        require(secret.value.isNotEmpty() && secret.value.none(Char::isISOControl)) {
            "the webhook needs a secret of one line"
        }
    }

    fun signed(body: String, now: Long): JsonPost {
        val mac = Mac.getInstance(HMAC).apply { init(SecretKeySpec(secret.value.toByteArray(), HMAC)) }
        val signature = HexFormat.of().formatHex(mac.doFinal("$now.$body".toByteArray()))
        return JsonPost(url, mapOf("X-Dispatch-Signature" to Secret("t=$now,v1=$signature")), body, timeLimit)
    }
}

internal class WebhookEvents(
    private val store: StateStore,
    private val target: WebhookTarget?,
    private val transport: HttpTransport,
    private val clock: Clock,
    private val log: (String) -> Unit,
) {
    fun queue(event: TicketEvent, pulls: List<Int>): Boolean =
        target == null ||
            change(event.ticket, pulls, "could not save the event ${event.type.label}") { state ->
                when {
                    state.events.any { it.id == event.id && (it.isSent || it.isWaiting) } -> Answer.Known(emptyList())
                    state.damaged.isEmpty() -> Answer.Known(listOf(waiting(event)))
                    else -> Answer.Missing(DAMAGED)
                }
            }

    fun withdrawReady(ticket: String, pulls: List<Int>): Boolean =
        change(ticket, pulls, "could not withdraw its ready event") { state ->
            val outdated = state.events.filter { it.isWaiting && it.body?.event == EventType.READY }
            val withdrawn = outdated.map { it.copy(body = null, retryAt = null) }
            if (state.damaged.isEmpty()) Answer.Known(withdrawn) else Answer.Missing(DAMAGED)
        }

    fun send(tickets: Map<String, List<Int>>) {
        if (target != null) tickets.all { (ticket, pulls) -> Delivery(ticket, pulls, target).sendAll() }
    }

    private fun change(
        ticket: String,
        pulls: List<Int>,
        failure: String,
        events: (TicketState) -> Answer<List<SentEvent>>,
    ): Boolean {
        val answer =
            store.read(ticket, pulls).flatMap(events).flatMap {
                if (it.isEmpty()) Answer.Known(Unit) else store.write(ticket, pulls, it)
            }
        if (answer is Answer.Missing) log("$ticket: $failure: ${answer.reason}")
        return answer is Answer.Known
    }

    private fun waiting(event: TicketEvent): SentEvent {
        val body =
            EventBody(
                id = event.id,
                time = now(),
                event = event.type,
                ticket = event.ticket,
                pr = event.pull?.toString().orEmpty(),
                sha = event.head.orEmpty(),
                note = noteOf(event.note),
            )
        return SentEvent(event.head, event.id, isSent = false, body)
    }

    private fun now(): Long = clock.instant().epochSecond

    private inner class Delivery(val ticket: String, val pulls: List<Int>, val target: WebhookTarget) {
        fun sendAll(): Boolean =
            when (val answer = store.read(ticket, pulls)) {
                is Answer.Known -> sendWaiting(answer.value)
                is Answer.Missing -> {
                    log("$ticket: could not read its events: ${answer.reason}")
                    true
                }
            }

        private fun sendWaiting(state: TicketState): Boolean {
            val waiting = state.events.filter { it.isWaiting }
            if (waiting.isNotEmpty() && state.damaged.isNotEmpty()) {
                log("$ticket: its events wait, because $DAMAGED")
                return true
            }
            return waiting.filter { (it.retryAt ?: 0) <= now() }.all(::send)
        }

        private fun send(event: SentEvent): Boolean {
            val body = event.body ?: return true
            val mark = record(event.copy(isSent = true, body = null, retryAt = null))
            if (mark is Answer.Missing) {
                record(event)
                log("webhook: could not send ${event.id}: ${mark.reason}")
                return true
            }
            val status = statusOf(target.signed(Json.encodeToString(body), now()))
            when (status) {
                null -> log("webhook: no answer for ${event.id}; not sent again, because it may have arrived")
                in 200..299 -> log("webhook: sent ${event.id}")
                else -> retryLater(event, body, status)
            }
            return status != NO_CONNECTION
        }

        private fun retryLater(event: SentEvent, body: EventBody, status: Int) {
            val answer = record(event.copy(retryAt = now().let { it + (it - body.time) }))
            val next =
                when (answer) {
                    is Answer.Known -> "will retry"
                    is Answer.Missing -> "not sent again, because of its record: ${answer.reason}"
                }
            log("webhook: ${event.id} was not accepted, HTTP ${"$status".padStart(3, '0')}; $next")
        }

        private fun record(event: SentEvent): Answer<TicketState> = store.write(ticket, pulls, listOf(event))
    }

    @Suppress("CaughtExceptionLogging") // -- its message can contain the host, and the caller logs the outcome
    private fun statusOf(post: JsonPost): Int? =
        try {
            transport.post(post).status
        } catch (_: NotSentException) {
            NO_CONNECTION
        } catch (cut: CutAnswerException) {
            cut.status
        } catch (_: IOException) {
            null
        }
}

private fun noteOf(text: String): String {
    val safe = redacted(text)
    return safe.substring(0, safe.offsetByCodePoints(0, minOf(NOTE_LENGTH, safe.codePointCount(0, safe.length))))
}
