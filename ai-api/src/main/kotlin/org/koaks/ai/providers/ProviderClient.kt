package org.koaks.ai.providers

import org.koaks.ai.Model
import org.koaks.ai.ModelRef
import org.koaks.ai.ReasoningEffort
import org.koaks.ai.eventModel
import org.koaks.ai.providers.protocol.Protocol
import org.koaks.ai.providers.transport.HttpTransport
import java.net.http.HttpClient
import java.time.Duration

/** Binds a configured endpoint to a protocol. Each collection owns its decoder. */
internal class ProviderClient(
    private val provider: String,
    baseUrl: String,
    headers: () -> Map<String, String>,
    timeout: Duration,
    private val maxOutputTokens: Int?,
    client: HttpClient?,
) : AutoCloseable {
    init {
        require(maxOutputTokens == null || maxOutputTokens > 0) { "Expected a positive token limit" }
    }

    private val transport = HttpTransport(baseUrl, headers, timeout, client)

    fun model(id: String, protocol: Protocol, defaultEffort: ReasoningEffort?): Model {
        require(id.isNotBlank()) { "A model id is required" }
        return eventModel(ModelRef(provider, id, protocol.id)) { request ->
            val limit = listOfNotNull(maxOutputTokens, request.maxOutputTokens).minOrNull()
            require(limit == null || limit > 0) { "Expected a positive token limit" }
            val effective = if (request.reasoningEffort == null && defaultEffort != null) {
                request.copy(reasoningEffort = defaultEffort)
            } else request
            val body = protocol.encode(id, effective, limit)
            val decoder = protocol.decoder(this)
            transport.post(protocol.path, body, decoder::accept)
            decoder.finish()
        }
    }

    override fun close() = transport.close()
}
