package dev.pmcb.dispatch.http

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.pmcb.dispatch.Secret
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

private fun withServer(answer: HttpExchange.() -> Unit, test: (URI) -> Unit) {
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/") { it.answer() }
    server.start()
    try {
        test(URI("http://${server.address.hostString}:${server.address.port}/graphql"))
    } finally {
        server.stop(0)
    }
}

private fun HttpExchange.send(status: Int, body: String) {
    val bytes = body.toByteArray()
    sendResponseHeaders(status, bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}

private fun postTo(uri: URI, key: String = "lin_secret", timeout: Duration = 10.seconds) =
    SystemHttpTransport().post(JsonPost(uri, mapOf("Authorization" to Secret(key)), """{"query":"é"}""", timeout))

class SystemHttpTransportSpec : FunSpec({
    test("a post sends its JSON and the key and gives the status and the body") {
        val received = mutableListOf<String?>()
        val answer: HttpExchange.() -> Unit = {
            received += listOf(requestMethod, requestURI.path)
            received += listOf("Authorization", "Content-Type").map(requestHeaders::getFirst)
            received += requestBody.readAllBytes().decodeToString()
            send(400, """{"errors":"ü"}""")
        }
        withServer(answer) { uri -> postTo(uri) shouldBe HttpAnswer(400, """{"errors":"ü"}""") }

        received shouldBe listOf("POST", "/graphql", "lin_secret", "application/json", """{"query":"é"}""")
    }

    test("a post does not follow a redirect with the key") {
        val paths = mutableListOf<String>()
        val answer: HttpExchange.() -> Unit = {
            paths += requestURI.path
            responseHeaders.add("Location", "/elsewhere")
            send(302, "")
        }
        withServer(answer) { uri -> postTo(uri).status shouldBe 302 }

        paths shouldBe listOf("/graphql")
    }

    listOf(false, true).forEach { startsAnswer ->
        test("a server that never ends its answer counts as no answer (headers sent: $startsAnswer)") {
            val done = CountDownLatch(1)
            val answer: HttpExchange.() -> Unit = {
                if (startsAnswer) {
                    sendResponseHeaders(200, 0)
                    responseBody.write(1)
                    responseBody.flush()
                }
                done.await()
            }
            withServer(answer) { uri ->
                val elapsed =
                    measureTime {
                        shouldThrow<IOException> { postTo(uri, timeout = 300.milliseconds) }.message shouldBe
                            "no answer in 300ms"
                    }
                done.countDown()
                elapsed shouldBeLessThan 8.seconds
            }
        }
    }

    test("a server that cannot be reached counts as no answer") {
        val loopback = InetAddress.getLoopbackAddress()
        val closedPort = ServerSocket(0, 1, loopback).use { it.localPort }

        shouldThrow<IOException> { postTo(URI("http://${loopback.hostAddress}:$closedPort/")) }.message shouldBe
            "java.net.ConnectException"
    }

    test("a request that found no connection surely did not arrive") {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { silent ->
            val address = "${silent.inetAddress.hostAddress}:${silent.localPort}"
            shouldThrow<NotSentException> { postTo(URI("https://$address/"), timeout = 300.milliseconds) }
            silent.close()
            shouldThrow<NotSentException> { postTo(URI("http://$address/")) }
            shouldThrow<NotSentException> { postTo(URI("https://$address/")) }
        }
    }

    test("a request without an answer may have arrived") {
        val done = CountDownLatch(1)
        withServer({ done.await() }) { uri ->
            shouldThrowExactly<IOException> { postTo(uri, timeout = 300.milliseconds) }
            done.countDown()
        }
        withServer({ close() }) { uri -> shouldThrowExactly<IOException> { postTo(uri) } }
    }

    listOf(false, true).forEach { isOpen ->
        test("the status counts although its body is cut (still open: $isOpen)") {
            val done = CountDownLatch(1)
            val answer: HttpExchange.() -> Unit = {
                requestBody.readAllBytes()
                sendResponseHeaders(503, 100)
                responseBody.write(1)
                responseBody.flush()
                if (isOpen) done.await()
                close()
            }
            withServer(answer) { uri ->
                shouldThrow<CutAnswerException> { postTo(uri, timeout = 500.milliseconds) }.status shouldBe 503
                done.countDown()
            }
        }
    }

    test("a post sends each of its headers") {
        val received = mutableListOf<String?>()
        val answer: HttpExchange.() -> Unit = {
            received += listOf("X-One", "X-Two", "Authorization").map(requestHeaders::getFirst)
            send(204, "")
        }
        withServer(answer) { uri ->
            val headers = mapOf("X-One" to Secret("1"), "X-Two" to Secret("2"))
            SystemHttpTransport().post(JsonPost(uri, headers, "{}", 10.seconds))
        }

        received shouldBe listOf("1", "2", null)
    }

    listOf("hidden\n", "hidden\r\nX-Other: 1", "hiddén hidden").forEachIndexed { index, key ->
        test("the malformed key $index is not sent or shown") {
            withServer({ error("got a request") }) { uri ->
                val failure = shouldThrow<IOException> { postTo(uri, key) }

                failure.message shouldBe "the key has characters that a header cannot have"
                failure.stackTraceToString() shouldNotContain "hidden"
            }
        }
    }
})
