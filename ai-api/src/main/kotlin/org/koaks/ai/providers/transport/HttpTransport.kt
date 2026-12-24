package org.koaks.ai.providers.transport

import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.concurrent.CompletionException
import kotlin.coroutines.resumeWithException

/** Send one HTTP request and deliver SSE frames to the caller in arrival order. */
internal class HttpTransport(
    baseUrl: String,
    private val headers: () -> Map<String, String>,
    private val timeout: Duration,
    private val client: HttpClient?,
) : AutoCloseable {
    private val base = URI.create(baseUrl.trimEnd('/') + "/")

    init {
        require(base.scheme in setOf("https", "http") && base.host != null && base.userInfo == null &&
            base.query == null && base.fragment == null) { "Expected an HTTP base URL without credentials or query" }
        require(timeout.toMillis() > 0) { "Expected a positive timeout" }
    }

    private val http = client ?: HttpClient.newBuilder().connectTimeout(timeout).build()

    suspend fun post(path: String, body: String, receive: suspend (data: String, event: String?) -> Unit) {
        val builder = HttpRequest.newBuilder(base.resolve(path))
            .timeout(timeout)
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(body))
        for ((name, value) in headers()) {
            require(value.all { it.code in 32..126 }) { "Invalid model request header" }
            builder.header(name, value)
        }
        val response = send(builder.build())
        response.body().use { input ->
            if (response.statusCode() !in 200..299) throw IOException("Model HTTP status ${response.statusCode()}")
            readEvents(input, timeout.toMillis(), receive)
        }
    }

    private suspend fun send(request: HttpRequest): HttpResponse<InputStream> =
        suspendCancellableCoroutine { continuation ->
            val future = http.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
            continuation.invokeOnCancellation { future.cancel(true) }
            future.whenComplete { response, failure ->
                if (failure == null) {
                    // The response may arrive while the collecting coroutine is being cancelled.
                    continuation.resume(response) { _, value, _ -> value.body().close() }
                } else {
                    val cause = if (failure is CompletionException) failure.cause else failure
                    val error = if (cause is HttpTimeoutException) HttpTimeoutException("Model request timed out")
                    else IOException("Model HTTP request failed")
                    continuation.resumeWithException(error)
                }
            }
        }

    override fun close() {
        if (client == null) http.close()
    }
}
