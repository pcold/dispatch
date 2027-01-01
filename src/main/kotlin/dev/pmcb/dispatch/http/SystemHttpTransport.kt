package dev.pmcb.dispatch.http

import dev.pmcb.dispatch.Secret
import java.io.IOException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublisher
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse.BodyHandlers
import java.nio.ByteBuffer
import java.util.concurrent.ExecutionException
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

internal class SystemHttpTransport : HttpTransport {
    private val client = HttpClient.newHttpClient()

    override fun post(request: JsonPost): HttpAnswer {
        val body = SingleUseBody(BodyPublishers.ofString(request.body))
        val post = HttpRequest.newBuilder(request.uri).header("Content-Type", "application/json").POST(body)
        request.headers.forEach { (name, value) -> post.header(name, headerValueOf(value)) }
        val exchange = client.sendAsync(post.build(), BodyHandlers.ofString())
        return try {
            val response = exchange.get(request.timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            HttpAnswer(response.statusCode(), response.body())
        } catch (error: TimeoutException) {
            exchange.cancel(true)
            throw body.failure("no answer in ${request.timeout}", error)
        } catch (error: ExecutionException) {
            throw body.failure("${error.cause}", error)
        }
    }
}

private class SingleUseBody(private val content: BodyPublisher) : BodyPublisher by content {
    private val isUnused = AtomicBoolean(true)

    override fun subscribe(subscriber: Flow.Subscriber<in ByteBuffer>) {
        check(isUnused.getAndSet(false)) { "the request has ended or is sent already" }
        content.subscribe(subscriber)
    }

    fun failure(message: String, cause: Exception): IOException =
        if (isUnused.getAndSet(false)) NotSentException(message, cause) else IOException(message, cause)
}

private fun headerValueOf(key: Secret): String =
    key.value.takeIf { value -> value.all { it in ' '..'~' } }
        ?: throw IOException("the key has characters that a header cannot have")
