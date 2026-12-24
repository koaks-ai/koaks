package org.koaks.ai.providers.protocol

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames
import org.koaks.ai.*

internal fun unsupported(message: String): Nothing = throw UnsupportedModelInputException(message)

internal fun MediaSource.Inline.dataUrl(): String = "data:$mediaType;base64,$base64"

internal fun ImageBlock.checkFormat() {
    val inline = source as? MediaSource.Inline ?: return
    if (inline.mediaType !in imageTypes) {
        unsupported("Expected a PNG, JPEG, GIF or WebP image")
    }
}

private val imageTypes = setOf("image/png", "image/jpeg", "image/gif", "image/webp")

internal fun FileBlock.uploadName(): String = filename ?: when ((source as? MediaSource.Inline)?.mediaType) {
    "application/pdf" -> "file.pdf"
    "text/plain" -> "file.txt"
    else -> unsupported("An inline file needs a filename with its extension")
}

internal val UserMessage.singleText: String?
    get() = (blocks.singleOrNull() as? TextBlock)?.text

@Serializable
internal enum class Role {
    @SerialName("system") System,
    @SerialName("user") User,
    @SerialName("assistant") Assistant,
    @SerialName("tool") Tool,
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class OpenAIUsage(
    @SerialName("input_tokens") @JsonNames("prompt_tokens") val input: Long? = null,
    @SerialName("output_tokens") @JsonNames("completion_tokens") val output: Long? = null,
    @SerialName("input_tokens_details") @JsonNames("prompt_tokens_details") val inputDetails: InputDetails? = null,
    @SerialName("output_tokens_details") @JsonNames("completion_tokens_details") val outputDetails: OutputDetails? = null,
) {
    @Serializable
    data class InputDetails(@SerialName("cached_tokens") val cached: Long? = null)

    @Serializable
    data class OutputDetails(@SerialName("reasoning_tokens") val reasoning: Long? = null)

    fun totals(): Usage? {
        if (input == null || output == null) return null
        return Usage(
            input, output,
            cacheReadInputTokens = inputDetails?.cached,
            reasoningTokens = outputDetails?.reasoning,
        )
    }
}
