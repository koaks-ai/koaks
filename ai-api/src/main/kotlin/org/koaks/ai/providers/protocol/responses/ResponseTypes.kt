package org.koaks.ai.providers.protocol.responses

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.*
import kotlinx.serialization.modules.SerializersModule
import org.koaks.ai.FinishReason
import org.koaks.ai.providers.protocol.OpenAIUsage
import org.koaks.ai.providers.protocol.Role
import org.koaks.ai.providers.protocol.incomingJson

internal val responsesJson = Json(incomingJson) {
    serializersModule = SerializersModule {
        // Ignore lifecycle notifications without relaxing validation of output items.
        polymorphicDefaultDeserializer(ResponseEvent::class) { ResponseEvent.Ignored.serializer() }
    }
}

@Serializable
internal data class ResponsesRequest(
    val model: String,
    val instructions: String?,
    val input: List<ResponseInput>,
    val tools: List<ResponseTool>?,
    @SerialName("max_output_tokens") val maxOutputTokens: Int?,
    @SerialName("tool_choice") val toolChoice: ImageChoice? = null,
    val reasoning: Reasoning? = null,
    val stream: Boolean = true,
    val store: Boolean = false,
    val include: List<String> = listOf("reasoning.encrypted_content"),
) {
    @Serializable data class ImageChoice(val type: String = "image_generation")
    @Serializable data class Reasoning(val effort: String)
}

@Serializable
internal sealed interface ResponseTool {
    @Serializable
    data class Function(
        val name: String,
        val description: String,
        val parameters: JsonObject,
        val type: String = "function",
    ) : ResponseTool

    @Serializable
    data class Image(
        val model: String?,
        @SerialName("output_format") val format: String,
        @SerialName("partial_images") val partialImages: Int,
        val type: String = "image_generation",
    ) : ResponseTool

    @Serializable
    data class VideoRead(val type: String = "video_read", val execution: String = "server") : ResponseTool
}

@Serializable
internal sealed interface ResponsePart {
    @Serializable data class Text(val text: String, val type: String = "input_text") : ResponsePart

    @Serializable
    class Image(
        @SerialName("image_url") val url: String? = null,
        @SerialName("file_id") val id: String? = null,
        val type: String = "input_image",
    ) : ResponsePart

    @Serializable
    class File(
        val filename: String? = null,
        @SerialName("file_data") val data: String? = null,
        @SerialName("file_url") val url: String? = null,
        @SerialName("file_id") val id: String? = null,
        val type: String = "input_file",
    ) : ResponsePart

    @Serializable
    data class Pcm(@SerialName("sample_rate") val sampleRate: Int, val type: String = "audio/pcm")

    @Serializable
    class Audio(
        @SerialName("audio_url") val url: String? = null,
        @SerialName("file_id") val id: String? = null,
        val format: Pcm? = null,
        val type: String = "input_audio",
    ) : ResponsePart

    @Serializable
    class Video(
        @SerialName("file_id") val id: String,
        val execution: String = "server",
        val type: String = "input_video_reference",
    ) : ResponsePart
}

@Serializable
internal sealed interface ResponseInput {
    @Serializable
    data class Message(val role: Role, val content: String) : ResponseInput

    @Serializable
    data class User(val content: List<ResponsePart>, val role: Role = Role.User) : ResponseInput

    @Serializable
    data class Call(
        @SerialName("call_id") val callId: String,
        val name: String,
        val arguments: String,
        val type: String = "function_call",
    ) : ResponseInput

    @Serializable
    data class Result(
        @SerialName("call_id") val callId: String,
        val output: String,
        val type: String = "function_call_output",
    ) : ResponseInput
}

/** Keep the original object for stateless replay, including fields this version doesn't interpret. */
@Serializable(with = ResponseOutput.Serializer::class)
internal class ResponseOutput private constructor(
    val item: ResponseItem,
    private val original: JsonElement,
) : ResponseInput {
    object Serializer : KSerializer<ResponseOutput> {
        override val descriptor = ResponseItem.serializer().descriptor

        override fun deserialize(decoder: Decoder): ResponseOutput {
            val source = decoder as JsonDecoder
            val original = source.decodeJsonElement()
            return ResponseOutput(source.json.decodeFromJsonElement(original), original)
        }

        override fun serialize(encoder: Encoder, value: ResponseOutput) {
            (encoder as JsonEncoder).encodeJsonElement(value.original)
        }
    }
}

@Serializable
internal sealed interface ResponseItem {
    val id: String?

    @Serializable @SerialName("image_generation_call")
    class GeneratedImage(
        override val id: String,
        val status: String? = null,
        val result: String? = null,
        @SerialName("output_format") val format: String? = null,
    ) : ResponseItem

    @Serializable @SerialName("video_read_call")
    class VideoRead(
        override val id: String? = null,
        @SerialName("call_id") val callId: String,
        val execution: String = "server",
    ) : ResponseItem

    @Serializable @SerialName("video_read_call_output")
    class VideoResult(
        override val id: String? = null,
        @SerialName("call_id") val callId: String,
        val status: String = "completed",
        val execution: String = "server",
    ) : ResponseItem

    @Serializable @SerialName("message")
    data class Message(override val id: String? = null, val content: List<Part> = emptyList()) : ResponseItem

    @Serializable @SerialName("reasoning")
    class Reasoning(
        override val id: String? = null,
        val summary: List<Part> = emptyList(),
        @SerialName("encrypted_content") val encryptedContent: String? = null,
    ) : ResponseItem

    @Serializable @SerialName("function_call")
    data class Function(
        override val id: String? = null,
        @SerialName("call_id") val callId: String,
        val name: String,
        val arguments: String? = null,
        val status: String? = null,
    ) : ResponseItem

    sealed interface Hosted : ResponseItem {
        override val id: String
        val status: String?
        val toolName: String
    }

    @Serializable @SerialName("web_search_call")
    data class WebSearch(
        override val id: String,
        override val status: String? = null,
        val action: JsonObject? = null,
    ) : Hosted {
        override val toolName get() = "web_search"
    }

    @Serializable @SerialName("file_search_call")
    data class FileSearch(override val id: String, override val status: String? = null) : Hosted {
        override val toolName get() = "file_search"
    }

    @Serializable @SerialName("code_interpreter_call")
    data class CodeInterpreter(override val id: String, override val status: String? = null) : Hosted {
        override val toolName get() = "code_interpreter"
    }

    @Serializable
    sealed interface Part {
        val text: String

        @Serializable @SerialName("output_text")
        data class Answer(override val text: String) : Part

        @Serializable @SerialName("summary_text")
        data class Summary(override val text: String) : Part

        @Serializable @SerialName("refusal")
        data class Refusal(@SerialName("refusal") override val text: String) : Part
    }
}

@Serializable
internal enum class ResponseStatus {
    @SerialName("completed") Completed,
    @SerialName("incomplete") Incomplete,
    @SerialName("failed") Failed,
}

@Serializable
internal data class ResponseBody(
    val status: ResponseStatus? = null,
    val output: List<ResponseOutput>? = null,
    val usage: OpenAIUsage? = null,
    @SerialName("incomplete_details") val incompleteDetails: IncompleteDetails? = null,
) {
    @Serializable
    data class IncompleteDetails(val reason: String? = null)
}

@Serializable
internal sealed interface ResponseEvent {
    @Serializable @SerialName("response.output_item.added")
    data class Added(
        @SerialName("output_index") val index: Int,
        @SerialName("item") val output: ResponseOutput,
    ) : ResponseEvent

    @Serializable @SerialName("response.output_item.done")
    data class Done(
        @SerialName("output_index") val index: Int,
        @SerialName("item") val output: ResponseOutput,
    ) : ResponseEvent

    sealed interface Located : ResponseEvent {
        val outputIndex: Int
        val itemId: String?
    }

    @Serializable @SerialName("response.image_generation_call.partial_image")
    class Preview(
        @SerialName("output_index") override val outputIndex: Int,
        @SerialName("item_id") override val itemId: String? = null,
        @SerialName("partial_image_index") val index: Int,
        @SerialName("partial_image_b64") val data: String,
        @SerialName("output_format") val format: String? = null,
    ) : Located

    @Serializable @SerialName("response.function_call_arguments.delta")
    data class ArgumentDelta(
        @SerialName("output_index") override val outputIndex: Int,
        @SerialName("item_id") override val itemId: String? = null,
        val delta: String,
    ) : Located

    @Serializable @SerialName("response.function_call_arguments.done")
    data class Arguments(
        @SerialName("output_index") override val outputIndex: Int,
        @SerialName("item_id") override val itemId: String? = null,
        val arguments: String,
    ) : Located

    sealed interface Part : Located {
        val index: Int
    }

    @Serializable @SerialName("response.content_part.added")
    data class ContentStart(
        @SerialName("output_index") override val outputIndex: Int,
        @SerialName("item_id") override val itemId: String? = null,
        @SerialName("content_index") override val index: Int,
    ) : Part

    @Serializable @SerialName("response.output_text.delta")
    data class TextDelta(
        @SerialName("output_index") override val outputIndex: Int,
        @SerialName("item_id") override val itemId: String? = null,
        @SerialName("content_index") override val index: Int,
        val delta: String,
    ) : Part

    @Serializable @SerialName("response.output_text.done")
    data class TextDone(
        @SerialName("output_index") override val outputIndex: Int,
        @SerialName("item_id") override val itemId: String? = null,
        @SerialName("content_index") override val index: Int,
        val text: String,
    ) : Part

    @Serializable @SerialName("response.refusal.delta")
    data class RefusalDelta(
        @SerialName("output_index") override val outputIndex: Int,
        @SerialName("item_id") override val itemId: String? = null,
        @SerialName("content_index") override val index: Int,
        val delta: String,
    ) : Part

    @Serializable @SerialName("response.refusal.done")
    data class RefusalDone(
        @SerialName("output_index") override val outputIndex: Int,
        @SerialName("item_id") override val itemId: String? = null,
        @SerialName("content_index") override val index: Int,
        val refusal: String,
    ) : Part

    @Serializable @SerialName("response.reasoning_summary_part.added")
    data class SummaryStart(
        @SerialName("output_index") override val outputIndex: Int,
        @SerialName("item_id") override val itemId: String? = null,
        @SerialName("summary_index") override val index: Int,
    ) : Part

    @Serializable @SerialName("response.reasoning_summary_text.delta")
    data class SummaryDelta(
        @SerialName("output_index") override val outputIndex: Int,
        @SerialName("item_id") override val itemId: String? = null,
        @SerialName("summary_index") override val index: Int,
        val delta: String,
    ) : Part

    @Serializable @SerialName("response.reasoning_summary_text.done")
    data class SummaryDone(
        @SerialName("output_index") override val outputIndex: Int,
        @SerialName("item_id") override val itemId: String? = null,
        @SerialName("summary_index") override val index: Int,
        val text: String,
    ) : Part

    @Serializable @SerialName("response.completed")
    data class Completed(val response: ResponseBody) : ResponseEvent

    @Serializable @SerialName("response.incomplete")
    data class Incomplete(val response: ResponseBody) : ResponseEvent

    @Serializable @SerialName("response.failed")
    data class Failed(val response: ResponseBody) : ResponseEvent

    @Serializable
    data object Ignored : ResponseEvent
}

internal enum class IncompleteReason(val wire: String, val reason: FinishReason) {
    MaxOutput("max_output_tokens", FinishReason.Length),
    Filter("content_filter", FinishReason.Filtered),
}
