package dev.pmcb.dispatch.http

import dev.pmcb.dispatch.Secret
import java.io.IOException
import java.net.URI
import kotlin.time.Duration

internal interface HttpTransport {
    fun post(request: JsonPost): HttpAnswer
}

internal data class JsonPost(val uri: URI, val headers: Map<String, Secret>, val body: String, val timeout: Duration)

internal data class HttpAnswer(val status: Int, val body: String)

internal class CutAnswerException(val status: Int, message: String, cause: Throwable? = null) :
    IOException(message, cause)

internal class NotSentException(message: String, cause: Throwable? = null) : IOException(message, cause)
