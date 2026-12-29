package org.koaks.ai.providers

import org.koaks.ai.Model
import org.koaks.ai.ModelConfig
import org.koaks.ai.providers.protocol.messages.Messages
import java.net.http.HttpClient
import java.time.Duration

/**
 * Shared Anthropic Messages endpoint. [providerId] is the public identity of this endpoint.
 * Closing this provider leaves a caller-supplied [client] open.
 */
class Anthropic(
    apiKey: String,
    baseUrl: String = "https://api.anthropic.com/v1",
    client: HttpClient? = null,
    timeout: Duration = Duration.ofSeconds(120),
    providerId: String = "anthropic",
) : AutoCloseable {
    private val provider = ProviderClient(
        providerId, baseUrl,
        { mapOf("x-api-key" to apiKey, "anthropic-version" to "2023-06-01") },
        timeout, client,
    )

    /** Messages requires an output limit from the model, the request or a budget policy. */
    @JvmOverloads
    fun messages(modelId: String, configure: ModelConfig.() -> Unit = {}): Model =
        provider.model(modelId, Messages, ModelConfig().apply(configure))

    override fun close() = provider.close()
}
