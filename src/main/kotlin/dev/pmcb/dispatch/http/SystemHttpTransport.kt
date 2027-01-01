package dev.pmcb.dispatch.http

import dev.pmcb.dispatch.Secret
import java.io.IOException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal class SystemHttpTransport : HttpTransport {
    private val client = HttpClient.newHttpClient()

    override fun post(request: JsonPost): HttpAnswer {
        val post =
            HttpRequest.newBuilder(request.uri)
                .header("Authorization", headerValueOf(request.authorization))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(request.body))
                .build()
        val exchange = client.sendAsync(post, BodyHandlers.ofString())
        return try {
            val response = exchange.get(request.timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            HttpAnswer(response.statusCode(), response.body())
        } catch (error: TimeoutException) {
            exchange.cancel(true)
            throw IOException("no answer in ${request.timeout}", error)
        } catch (error: ExecutionException) {
            throw IOException("${error.cause}", error)
        }
    }
}

private fun headerValueOf(key: Secret): String =
    key.value.takeIf { value -> value.all { it in ' '..'~' } }
        ?: throw IOException("the key has characters that a header cannot have")
