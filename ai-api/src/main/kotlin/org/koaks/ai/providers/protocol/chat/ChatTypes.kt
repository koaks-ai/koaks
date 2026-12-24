package org.koaks.ai.providers.protocol.chat

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import org.koaks.ai.FinishReason
import org.koaks.ai.providers.protocol.OpenAIUsage
import org.koaks.ai.providers.protocol.Role

@Serializable
internal data class ChatRequest(
    val model: String,
    val messages: List<ChatMessage>,
    val tools: List<ChatTool>?,
    @SerialName("max_completion_tokens") val maxCompletionTokens: Int?,
    @SerialName("reasoning_effort") val reasoningEffort: String? = null,
    val stream: Boolean = true,
    @SerialName("stream_options") val streamOptions: StreamOptions = StreamOptions(),
) {
    @Serializable
    data class StreamOptions(@SerialName("include_usage") val includeUsage: Boolean = true)
}

@Serializable
internal sealed interface ChatMessage {
    @Serializable
    data class Plain(
        val role: Role,
        val content: String? = null,
        @SerialName("tool_calls") val toolCalls: List<ChatCall>? = null,
        @SerialName("tool_call_id") val toolCallId: String? = null,
    ) : ChatMessage

    @Serializable
    data class User(val content: List<ChatPart>, val role: Role = Role.User) : ChatMessage
}

@Serializable
internal sealed interface ChatPart {
    @Serializable data class Text(val text: String, val type: String = "text") : ChatPart
    @Serializable data class Link(val url: String)
    @Serializable data class Image(@SerialName("image_url") val image: Link, val type: String = "image_url") : ChatPart
    @Serializable data class Video(@SerialName("video_url") val video: Link, val type: String = "video_url") : ChatPart
    @Serializable data class AudioData(val data: String, val format: String)
    @Serializable data class Audio(@SerialName("input_audio") val audio: AudioData, val type: String = "input_audio") : ChatPart
    @Serializable data class FileData(
        val filename: String? = null,
        @SerialName("file_data") val data: String? = null,
        @SerialName("file_id") val id: String? = null,
    )
    @Serializable data class File(val file: FileData, val type: String = "file") : ChatPart
}

@Serializable
internal data class ChatTool(val function: Function, val type: String = "function") {
    @Serializable
    data class Function(val name: String, val description: String, val parameters: JsonObject)
}

@Serializable
internal data class ChatCall(val id: String, val function: Function, val type: String = "function") {
    @Serializable
    data class Function(val name: String, val arguments: String)
}

@Serializable
internal data class ChatChunk(val choices: List<Choice> = emptyList(), val usage: OpenAIUsage? = null) {
    @Serializable
    data class Choice(
        val index: Int,
        val delta: Delta,
        @SerialName("finish_reason") val finishReason: String? = null,
    )

    @Serializable
    data class Delta(
        val content: String? = null,
        val refusal: String? = null,
        @SerialName("tool_calls") val toolCalls: List<CallDelta>? = null,
    )

    @Serializable
    data class CallDelta(val index: Int, val function: FunctionDelta, val id: String? = null, val type: String? = null)

    @Serializable
    data class FunctionDelta(val name: String? = null, val arguments: String? = null)
}

internal enum class ChatStop(val wire: String, val reason: FinishReason) {
    Stop("stop", FinishReason.Stop),
    ToolCalls("tool_calls", FinishReason.ToolCalls),
    Length("length", FinishReason.Length),
    Filter("content_filter", FinishReason.Filtered),
}
