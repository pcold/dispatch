package dev.pmcb.dispatch.http

import dev.pmcb.dispatch.Secret
import java.net.URI
import kotlin.time.Duration

internal interface HttpTransport {
    fun post(request: JsonPost): HttpAnswer
}

internal data class JsonPost(val uri: URI, val authorization: Secret, val body: String, val timeout: Duration)

internal data class HttpAnswer(val status: Int, val body: String)
