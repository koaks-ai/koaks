package org.koaks.ai.providers

import org.koaks.ai.Model
import org.koaks.ai.ReasoningEffort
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

/**
 * Shared OpenAI or compatible endpoint. Include the API version in [baseUrl].
 * Pass a null [apiKey] for a keyless local server. Caller-supplied clients remain caller-owned.
 */
class OpenAI(
    apiKey: String?,
    baseUrl: String = "https://api.openai.com/v1",
    client: HttpClient? = null,
    timeout: Duration = Duration.ofSeconds(120),
    maxOutputTokens: Int? = null,
) : AutoCloseable {
    private val provider = ProviderClient(
        "openai", baseUrl,
        { if (apiKey == null) emptyMap() else mapOf("Authorization" to "Bearer $apiKey") },
        timeout, maxOutputTokens, client,
    )

    /** Enable [videoUrl] only for compatible endpoints that implement the video_url extension. */
    @JvmOverloads
    fun chatCompletions(
        modelId: String,
        videoUrl: Boolean = false,
        reasoningEffort: ReasoningEffort? = null,
    ): Model = provider.model(modelId, ChatCompletions(videoUrl), reasoningEffort)

    @JvmOverloads
    fun responses(
        modelId: String,
        imageGeneration: ImageGeneration? = null,
        reasoningEffort: ReasoningEffort? = null,
    ): Model = provider.model(modelId, Responses(imageGeneration), reasoningEffort)

    override fun close() = provider.close()
}
