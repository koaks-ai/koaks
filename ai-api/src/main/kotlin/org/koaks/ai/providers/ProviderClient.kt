package org.koaks.ai.providers

import org.koaks.ai.EventModel
import org.koaks.ai.Model
import org.koaks.ai.ModelConfig
import org.koaks.ai.ModelRef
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
    client: HttpClient?,
) : AutoCloseable {
    private val transport = HttpTransport(baseUrl, headers, timeout, client)

    fun model(id: String, protocol: Protocol, config: ModelConfig): Model =
        EventModel(ModelRef(provider, id, protocol.id), config) { request ->
            val body = protocol.encode(id, request)
            val decoder = protocol.decoder(this)
            transport.post(protocol.path, body, decoder::accept)
            decoder.finish()
        }

    override fun close() = transport.close()
}
