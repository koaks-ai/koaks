package org.koaks.ai.providers

import org.koaks.ai.Model
import org.koaks.ai.ModelConfig
import org.koaks.ai.providers.protocol.chat.ChatCompletions
import org.koaks.ai.providers.protocol.responses.Responses
import java.net.http.HttpClient
import java.time.Duration

/** Opt-in hosted image generation in Responses. [model] selects the image tool, not the text model. */
data class ImageGeneration(
    val model: String? = null,
    val format: Format = Format.PNG,
    val partialImages: Int = 0,
    val force: Boolean = false,
) {
    enum class Format { PNG, JPEG, WEBP }

    init {
        require(model == null || model.isNotBlank())
        require(partialImages in 0..3) { "Expected zero to three image previews" }
    }
}

class ChatCompletionsConfig internal constructor() : ModelConfig() {
    /** Enable video_url only on gateways that explicitly support it. */
    var videoUrl: Boolean = false
}

class ResponsesConfig internal constructor() : ModelConfig() {
    var imageGeneration: ImageGeneration? = null
}

/**
 * Shared OpenAI or compatible endpoint. Include the API version in [baseUrl].
 * Pass a null [apiKey] for a keyless local server. Caller-supplied clients remain caller-owned.
 * [providerId] identifies this endpoint in model metadata and public events.
 */
class OpenAI(
    apiKey: String?,
    baseUrl: String = "https://api.openai.com/v1",
    client: HttpClient? = null,
    timeout: Duration = Duration.ofSeconds(120),
    providerId: String = "openai",
) : AutoCloseable {
    private val provider = ProviderClient(
        providerId, baseUrl,
        { if (apiKey == null) emptyMap() else mapOf("Authorization" to "Bearer $apiKey") },
        timeout, client,
    )

    @JvmOverloads
    fun chatCompletions(modelId: String, configure: ChatCompletionsConfig.() -> Unit = {}): Model {
        val config = ChatCompletionsConfig().apply(configure)
        return provider.model(modelId, ChatCompletions(config.videoUrl), config)
    }

    @JvmOverloads
    fun responses(modelId: String, configure: ResponsesConfig.() -> Unit = {}): Model {
        val config = ResponsesConfig().apply(configure)
        return provider.model(modelId, Responses(config.imageGeneration), config)
    }

    override fun close() = provider.close()
}
