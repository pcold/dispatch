package dev.pmcb.dispatch.events

import dev.pmcb.dispatch.LinearComment
import dev.pmcb.dispatch.Secret
import dev.pmcb.dispatch.TestClock
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.known
import dev.pmcb.dispatch.http.CutAnswerException
import dev.pmcb.dispatch.http.HttpAnswer
import dev.pmcb.dispatch.http.HttpTransport
import dev.pmcb.dispatch.http.JsonPost
import dev.pmcb.dispatch.http.NotSentException
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.state.EventType
import dev.pmcb.dispatch.state.StoreTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.URI
import java.time.Instant
import kotlin.time.Duration.Companion.seconds

private const val URL = "https://hooks.example/private-path"
private const val SECRET = "hook secret"
private const val TIME = 1767323045L
private const val STUCK_BODY =
    """{"id":"ABC-1-stuck-9","time":1767323045,"event":"stuck","ticket":"ABC-1","pr":"","sha":"",""" +
        """"note":"\"quoted\" [redacted]"}"""
private const val STUCK_SIGNATURE = "50a97a8e097b5af39445788d7a656917f134d1edf121784ed2706d61880ce772"
private val onSeven = mapOf("ABC-1" to listOf(7))
private val onIssue = mapOf("ABC-1" to emptyList<Int>())

private class EventTest(target: WebhookTarget? = WebhookTarget(URI(URL), Secret(SECRET))) : HttpTransport {
    val records = StoreTest()
    val clock = TestClock(Instant.ofEpochSecond(TIME))
    val posts = mutableListOf<JsonPost>()
    val log = mutableListOf<String>()
    val answers = ArrayDeque<() -> Int>()
    val events = WebhookEvents(records.store, target, this, clock, log::add)

    override fun post(request: JsonPost): HttpAnswer {
        posts += request
        return HttpAnswer(answers.removeFirstOrNull()?.invoke() ?: 200, "")
    }

    fun queue(
        key: String = "9",
        type: EventType = EventType.STUCK,
        ticket: String = "ABC-1",
        note: String = "",
        pulls: List<Int> = listOf(7),
    ) = events.queue(TicketEvent(type, ticket, key, note = note), pulls)

    fun sent(field: String): List<String> =
        posts.map { Json.parseToJsonElement(it.body).jsonObject.getValue(field).jsonPrimitive.content }

    fun sendAgain(tickets: Map<String, List<Int>> = onSeven): List<String> {
        posts.clear()
        events.send(tickets)
        return sent("id")
    }

    fun failWrites(isApplied: Boolean = false) {
        records.gitHub.answer = { words ->
            val isWrite = "POST" in words || "PATCH" in words
            val outcome = if (!isWrite || isApplied) records.answer(words) else null
            if (isWrite) Outcome(1, errors = "HTTP 502") else checkNotNull(outcome)
        }
    }

    fun repair() {
        records.gitHub.answer = { records.answer(it) }
    }
}

class WebhookEventsSpec : FunSpec({
    test("an event is sent once with a valid signature") {
        EventTest().run {
            queue(note = "\"quoted\" ghp_abc123") shouldBe true
            queue(note = "another text") shouldBe true
            records.recordsOf(7) shouldBe 1

            events.send(onSeven)

            val post = posts.single()
            post.body shouldBe STUCK_BODY
            post.headers shouldBe mapOf("X-Dispatch-Signature" to Secret("t=$TIME,v1=$STUCK_SIGNATURE"))
            "${post.uri}" shouldBe URL
            post.timeout shouldBe 10.seconds
            log shouldBe listOf("webhook: sent ABC-1-stuck-9")
            queue() shouldBe true
            sendAgain().shouldBeEmpty()
            queue(key = "10") shouldBe true
            sendAgain() shouldBe listOf("ABC-1-stuck-10")
        }
    }

    test("an event has its pull request and head") {
        EventTest().run {
            val ready = TicketEvent(EventType.READY, "ABC-1", "7-$HEAD", pull = 7, head = HEAD, note = "PR #7")
            events.queue(ready, listOf(7)) shouldBe true
            queue()

            events.send(onSeven)

            posts.first().body shouldBe
                """{"id":"ABC-1-ready-7-$HEAD","time":$TIME,"event":"ready","ticket":"ABC-1",""" +
                """"pr":"7","sha":"$HEAD","note":"PR #7"}"""
            sent("pr") shouldBe listOf("7", "")
            sent("sha") shouldBe listOf(HEAD, "")
        }
    }

    test("an event of a ticket without a pull request is recorded on its issue") {
        EventTest().run {
            queue(pulls = emptyList()) shouldBe true
            records.linear.comments.size shouldBe 1
            sendAgain(onIssue) shouldBe listOf("ABC-1-stuck-9")
            sendAgain(onIssue).shouldBeEmpty()
            queue(key = "10", pulls = emptyList())
            records.onPulls.keys.shouldBeEmpty()

            sendAgain(onSeven) shouldBe listOf("ABC-1-stuck-10")
            sendAgain(onSeven).shouldBeEmpty()
        }
    }

    test("an event is marked as sent before it leaves") {
        EventTest().run {
            queue()
            answers += { if (records.read(7).wasSent("ABC-1-stuck-9")) 200 else error("not marked") }

            sendAgain().size shouldBe 1
        }
    }

    test("a note keeps its quotes and line breaks") {
        EventTest().run {
            val note = "a \"b\" \\ é\n\tc \u0001 {x} ``` sk-ant gh_x"
            queue(key = "1", note = note)
            queue(key = "2", note = "")

            events.send(onSeven)

            sent("note") shouldBe listOf(note, "")
        }
    }

    test("what looks like a token is redacted before the note is cut") {
        EventTest().run {
            val tokens = listOf("sk-ant-api03-A_b", "ghp_1", "gho_x-y", "github_pat_11A_z")
            queue(key = "1", note = tokens.joinToString(" "))
            queue(key = "2", note = "x".repeat(295) + " ghp_secret")
            queue(key = "3", note = "😀".repeat(301))

            events.send(onSeven)

            sent("note") shouldBe
                listOf(List(4) { "[redacted]" }.joinToString(" "), "x".repeat(295) + " [red", "😀".repeat(300))
            tokens.forEach { "${records.onPulls}" shouldNotContain it }
        }
    }

    test("no event is recorded or sent while a record is damaged") {
        EventTest().run {
            queue(key = "1")
            sendAgain().size shouldBe 1
            queue(key = "2")
            val intact = records.onPulls.getValue(7).single()
            records.onPulls.getValue(7)[0] = intact.replace("\"isSent\":true", "\"isSent\":tru")
            log.clear()

            queue(key = "1") shouldBe true
            queue(key = "3") shouldBe false
            sendAgain().shouldBeEmpty()
            log shouldBe
                listOf(
                    "ABC-1: could not save the event stuck: a record is damaged",
                    "ABC-1: its events wait, because a record is damaged",
                )

            records.onPulls.getValue(7)[0] = intact
            sendAgain() shouldBe listOf("ABC-1-stuck-2")
        }
    }

    test("no event is withdrawn while a record is damaged") {
        EventTest().run {
            queue("7-b", EventType.READY)
            sendAgain().size shouldBe 1
            val intact = records.onPulls.getValue(7).single()
            records.onPulls.getValue(7)[0] = intact.replace("\"isSent\":true", "\"isSent\":tru")
            log.clear()

            events.withdrawReady("ABC-1", listOf(7)) shouldBe false
            log.single() shouldBe "ABC-1: could not withdraw its ready event: a record is damaged"

            records.onPulls.getValue(7)[0] = intact
            events.withdrawReady("ABC-1", listOf(7)) shouldBe true
            queue("7-b", EventType.READY) shouldBe true
            sendAgain().shouldBeEmpty()
        }
    }

    test("a ticket without an answer does not hold up the next") {
        EventTest().run {
            queue()
            queue(ticket = "ABC-2", pulls = listOf(8))
            records.gitHub.answer = { if ("7" in it) Outcome(1, errors = "HTTP 502") else records.answer(it) }

            sendAgain(onSeven + ("ABC-2" to listOf(8))) shouldBe listOf("ABC-2-stuck-9")
            log.first() shouldBe "ABC-1: could not read its events: HTTP 502"
            sendAgain(emptyMap()).shouldBeEmpty()
        }
    }

    test("withdrawing removes only the waiting ready events of the ticket") {
        EventTest().run {
            events.withdrawReady("ABC-1", listOf(7)) shouldBe true
            records.onPulls.keys.shouldBeEmpty()
            queue("6-a", EventType.READY)
            events.send(onSeven)
            queue("7-b", EventType.READY)
            queue("7", EventType.MERGED)
            queue("8-c", EventType.READY, ticket = "ABC-12", pulls = listOf(8))

            events.withdrawReady("ABC-1", listOf(7)) shouldBe true

            records.read(7).wasSent("ABC-1-ready-6-a") shouldBe true
            sendAgain(onSeven + ("ABC-12" to listOf(8))) shouldBe listOf("ABC-1-merged-7", "ABC-12-ready-8-c")
        }
    }

    test("a withdrawn event can be recorded and sent again") {
        EventTest().run {
            queue("7-b", EventType.READY)
            failWrites()
            events.withdrawReady("ABC-1", listOf(7)) shouldBe false
            log.single() shouldBe "ABC-1: could not withdraw its ready event: HTTP 502"
            repair()
            events.withdrawReady("ABC-1", listOf(7)) shouldBe true
            sendAgain().shouldBeEmpty()

            queue("7-b", EventType.READY) shouldBe true

            sendAgain() shouldBe listOf("ABC-1-ready-7-b")
        }
    }

    test("without a target nothing is recorded or sent") {
        EventTest(target = null).run {
            queue() shouldBe true
            events.send(onSeven)

            posts.shouldBeEmpty()
            records.gitHub.calls.shouldBeEmpty()
            records.linear.posts.shouldBeEmpty()
        }
    }

    test("a target needs an https URL with a host and a secret") {
        listOf("http://hooks.example/x", "hooks.example/x", "https:///x", "https://a_b/x", "").forEach { url ->
            shouldThrow<IllegalArgumentException> { WebhookTarget(URI(url), Secret(SECRET)) }.message shouldBe
                "the webhook needs an https URL with a host"
        }
        listOf("", "$SECRET\n", "a\tb").forEach { secret ->
            shouldThrow<IllegalArgumentException> { WebhookTarget(URI(URL), Secret(secret)) }.message shouldBe
                "the webhook needs a secret of one line"
        }
        listOf("hooks.example", SECRET).forEach {
            "${WebhookTarget(URI(URL), Secret(SECRET))}" shouldNotContain it
        }
    }

    test("each 2xx answer accepts an event") {
        EventTest().run {
            listOf(200, 202, 299).forEach { status ->
                queue(key = "$status")
                answers += { status }
                sendAgain() shouldBe listOf("ABC-1-stuck-$status")
                sendAgain().shouldBeEmpty()
            }
        }
    }

    test("an event that is refused is sent again and does not hold up the next") {
        EventTest().run {
            listOf("1", "2", "3", "4").forEach { queue(key = it) }
            answers += listOf({ 500 }, { 302 }, { 404 })

            sendAgain().size shouldBe 4
            log.first() shouldBe "webhook: ABC-1-stuck-1 was not accepted, HTTP 500; will retry"
            queue(key = "1") shouldBe true

            sendAgain() shouldBe listOf("ABC-1-stuck-1", "ABC-1-stuck-2", "ABC-1-stuck-3")
            sendAgain().shouldBeEmpty()
        }
    }

    test("the status of a cut answer decides whether an event is sent again") {
        EventTest().run {
            queue(key = "1")
            queue(key = "2")
            answers += listOf({ throw CutAnswerException(503, "cut") }, { throw CutAnswerException(200, "cut") })

            sendAgain().size shouldBe 2
            sendAgain() shouldBe listOf("ABC-1-stuck-1")
        }
    }

    test("a retry waits as long as the event has waited") {
        EventTest().run {
            queue()
            val tries =
                (0L..1_000L).filter { minute ->
                    clock.now = Instant.ofEpochSecond(TIME + minute * 60)
                    answers.clear()
                    answers += { 500 }
                    sendAgain().isNotEmpty()
                }

            tries shouldBe listOf(0L, 1, 2, 4, 8, 16, 32, 64, 128, 256, 512)
            sent("time").shouldBeEmpty()
            clock.now = Instant.ofEpochSecond(TIME + 1_024 * 60)
            answers.clear()
            sendAgain().size shouldBe 1
            sent("time") shouldBe listOf("$TIME")
        }
    }

    test("without a connection every event waits") {
        EventTest().run {
            queue(key = "1")
            queue(key = "2")
            queue(ticket = "ABC-2", pulls = listOf(8))
            val tickets = onSeven + ("ABC-2" to listOf(8))
            answers += { throw NotSentException("no route to hooks.example") }

            sendAgain(tickets) shouldBe listOf("ABC-1-stuck-1")
            log shouldBe listOf("webhook: ABC-1-stuck-1 was not accepted, HTTP 000; will retry")

            sendAgain(tickets) shouldBe listOf("ABC-1-stuck-1", "ABC-1-stuck-2", "ABC-2-stuck-9")
        }
    }

    test("an event without an answer is not sent again") {
        EventTest().run {
            queue(key = "1")
            queue(key = "2")
            answers += { throw IOException("hooks.example closed the connection") }

            sendAgain().size shouldBe 2
            log.first() shouldBe
                "webhook: no answer for ABC-1-stuck-1; not sent again, because it may have arrived"

            sendAgain().shouldBeEmpty()
        }
    }

    test("an event that cannot be recorded is reported and recorded later") {
        EventTest().run {
            failWrites()
            queue() shouldBe false
            log.single() shouldBe "ABC-1: could not save the event stuck: HTTP 502"

            repair()
            queue() shouldBe true
            sendAgain() shouldBe listOf("ABC-1-stuck-9")
        }
    }

    test("an event that cannot be marked as sent is not sent") {
        EventTest().run {
            queue()
            failWrites()
            sendAgain().shouldBeEmpty()
            log.single() shouldBe "webhook: could not send ABC-1-stuck-9: HTTP 502"

            repair()
            sendAgain() shouldBe listOf("ABC-1-stuck-9")
        }
    }

    test("a mark without an answer is taken back") {
        EventTest().run {
            queue()
            failWrites(isApplied = true)
            sendAgain().shouldBeEmpty()
            repair()
            sendAgain() shouldBe listOf("ABC-1-stuck-9")
            sendAgain().shouldBeEmpty()
        }
    }

    test("a refusal that cannot be recorded is reported") {
        EventTest().run {
            queue()
            answers += { 500.also { failWrites() } }
            sendAgain().size shouldBe 1
            log.single() shouldBe
                "webhook: ABC-1-stuck-9 was not accepted, HTTP 500; not sent again, because of its record: HTTP 502"
            repair()
            sendAgain().shouldBeEmpty()
        }
    }

    test("neither the URL nor the secret is logged or recorded or passed to gh") {
        EventTest().run {
            queue(pulls = emptyList())
            answers += listOf({ throw NotSentException(URL) }, { 500 }, { throw IOException(URL) })

            listOf(onIssue, onSeven, onSeven).forEach { events.send(it) }

            log.size shouldBe 3
            val written = log + records.linear.comments.map(LinearComment::body) + records.gitHub.runner.commands
            listOf("hooks.example", "private-path", SECRET).forEach { "$written" shouldNotContain it }
            records.store.read("ABC-1", listOf(7)).known().wasSent("ABC-1-stuck-9") shouldBe true
        }
    }
})
