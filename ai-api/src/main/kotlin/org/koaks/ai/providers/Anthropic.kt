package org.koaks.ai.providers

import org.koaks.ai.Model
import org.koaks.ai.ReasoningEffort
import org.koaks.ai.providers.protocol.messages.Messages
import java.net.http.HttpClient
import java.time.Duration

/**
 * Shared Anthropic Messages endpoint. The lower of [maxOutputTokens] and the request limit wins.
 * Closing this provider leaves a caller-supplied [client] open.
 */
class Anthropic(
    apiKey: String,
    baseUrl: String = "https://api.anthropic.com/v1",
    client: HttpClient? = null,
    timeout: Duration = Duration.ofSeconds(120),
    maxOutputTokens: Int = 4096,
) : AutoCloseable {
    private val provider = ProviderClient(
        "anthropic", baseUrl,
        { mapOf("x-api-key" to apiKey, "anthropic-version" to "2023-06-01") },
        timeout, maxOutputTokens, client,
    )

    @JvmOverloads
    fun messages(modelId: String, reasoningEffort: ReasoningEffort? = null): Model =
        provider.model(modelId, Messages, reasoningEffort)

    override fun close() = provider.close()
}
