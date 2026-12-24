package org.koaks.ai.providers.transport

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import org.koaks.ai.ModelProtocolException
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.http.HttpTimeoutException

/** Parse only the SSE envelope. A JSON decoder, not the transport, owns completion markers. */
internal suspend fun readEvents(
    input: InputStream,
    idleMillis: Long,
    receive: suspend (data: String, event: String?) -> Unit,
) {
    // Invalid UTF-8 must not silently change a tool argument into a replacement character.
    val reader = InputStreamReader(input, Charsets.UTF_8.newDecoder()).buffered()
    val data = StringBuilder()
    var event: String? = null
    var first = true
    while (true) {
        // Keep the collector on its original context. Only blocking reads run on IO workers.
        var next: String? = null
        withTimeoutOrNull(idleMillis) {
            try {
                runInterruptible(Dispatchers.IO) { next = reader.readLine() }
            } catch (failure: IOException) {
                // The JDK response stream wraps a thread interruption in IOException.
                currentCoroutineContext().ensureActive()
                throw failure
            }
        } ?: throw HttpTimeoutException("Timed out reading model stream")
        val line = next?.let { if (first) it.removePrefix("\uFEFF") else it } ?: break
        first = false
        if (line.isEmpty()) {
            if (data.isNotEmpty()) receive(data.substring(0, data.length - 1), event)
            data.clear()
            event = null
            continue
        }
        val value = line.substringAfter(':', "").removePrefix(" ")
        when (line.substringBefore(':')) {
            "data" -> data.append(value).append('\n')
            "event" -> event = value.ifEmpty { null }
        }
    }
    if (data.isNotEmpty()) throw ModelProtocolException("Unterminated SSE frame")
}
