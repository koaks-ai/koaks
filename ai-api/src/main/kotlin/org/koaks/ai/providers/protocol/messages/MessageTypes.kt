package org.koaks.ai.providers.protocol.messages

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.*
import kotlinx.serialization.modules.SerializersModule
import org.koaks.ai.FinishReason
import org.koaks.ai.ToolResultBlock
import org.koaks.ai.Usage
import org.koaks.ai.providers.protocol.Role
import org.koaks.ai.providers.protocol.incomingJson

internal val messagesJson = Json(incomingJson) {
    serializersModule = SerializersModule {
        polymorphicDefaultDeserializer(MessageEvent::class) { MessageEvent.Ignored.serializer() }
        polymorphicDefaultDeserializer(ClaudeBlock::class) { name ->
            if (name?.endsWith("_tool_result") == true) ClaudeBlock.HostedResult.serializer() else null
        }
    }
}

@Serializable
internal data class MessagesRequest(
    val model: String,
    val messages: List<ClaudeMessage>,
    val system: String?,
    @SerialName("max_tokens") val maxTokens: Int,
    val tools: List<Tool>?,
    @SerialName("output_config") val outputConfig: OutputConfig? = null,
    val stream: Boolean = true,
) {
    @Serializable data class OutputConfig(val effort: String)

    @Serializable
    data class Tool(val name: String, val description: String, @SerialName("input_schema") val inputSchema: JsonObject)
}

@Serializable
internal sealed interface ClaudeMessage {
    @Serializable
    data class User(val content: String, val role: Role = Role.User) : ClaudeMessage

    @Serializable
    data class Blocks(val role: Role, val content: List<BlockPayload>) : ClaudeMessage
}

@Serializable
internal sealed interface ClaudeSource {
    @Serializable @SerialName("base64")
    class Inline(@SerialName("media_type") val mediaType: String, val data: String) : ClaudeSource

    @Serializable @SerialName("text")
    class Text(val data: String, @SerialName("media_type") val mediaType: String = "text/plain") : ClaudeSource

    @Serializable @SerialName("url")
    class Url(val url: String) : ClaudeSource

    @Serializable @SerialName("file")
    class File(@SerialName("file_id") val id: String) : ClaudeSource
}

@Serializable
internal sealed interface ClaudeBlock {
    @Serializable @SerialName("image")
    class Image(val source: ClaudeSource) : ClaudeBlock

    @Serializable @SerialName("document")
    class Document(val source: ClaudeSource, val title: String? = null) : ClaudeBlock

    @Serializable @SerialName("text")
    data class Text(val text: String = "") : ClaudeBlock

    @Serializable @SerialName("thinking")
    class Thinking(val thinking: String = "", val signature: String = "") : ClaudeBlock

    @Serializable @SerialName("redacted_thinking")
    class Redacted(val data: String) : ClaudeBlock

    sealed interface Call : ClaudeBlock {
        val id: String
        val name: String
        val input: JsonObject?
    }

    @Serializable @SerialName("tool_use")
    data class Local(override val id: String, override val name: String, override val input: JsonObject? = null) : Call

    @Serializable @SerialName("server_tool_use")
    data class Hosted(override val id: String, override val name: String, override val input: JsonObject? = null) : Call

    @Serializable @SerialName("tool_result")
    data class Result(
        @SerialName("tool_use_id") val toolUseId: String,
        val content: String,
        @SerialName("is_error") val isError: Boolean,
    ) : ClaudeBlock

    // Hosted tools have distinct, extensible result formats. Only expose their display fields.
    @Serializable
    class HostedResult(@SerialName("tool_use_id") val id: String, private val content: JsonElement? = null) : ClaudeBlock {
        @Serializable
        private class Display(val title: String? = null, val text: String? = null, val type: String? = null)

        fun visible(): ToolResultBlock {
            val entries = when (content) {
                is JsonArray -> content.map { messagesJson.decodeFromJsonElement<Display>(it) }
                is JsonObject -> listOf(messagesJson.decodeFromJsonElement<Display>(content))
                else -> emptyList()
            }
            val text = entries.mapNotNull { it.title ?: it.text }.joinToString("\n")
            return ToolResultBlock(id, text, entries.any { it.type?.endsWith("_error") == true })
        }
    }
}

/** Retain unknown provider fields when updating streamed values, including signed blocks. */
@Serializable(with = BlockPayload.Serializer::class)
internal class BlockPayload(val value: ClaudeBlock, private val original: JsonObject? = null) {
    fun withValue(block: ClaudeBlock): BlockPayload = BlockPayload(block, original)

    object Serializer : KSerializer<BlockPayload> {
        override val descriptor = ClaudeBlock.serializer().descriptor

        override fun deserialize(decoder: Decoder): BlockPayload {
            val source = decoder as JsonDecoder
            val raw = source.decodeJsonElement().jsonObject
            return BlockPayload(source.json.decodeFromJsonElement(raw), raw)
        }

        override fun serialize(encoder: Encoder, value: BlockPayload) {
            val original = value.original
            val result = when {
                original == null -> blockJson.encodeToJsonElement(value.value)
                value.value is ClaudeBlock.HostedResult -> original
                else -> JsonObject(original + messagesJson.encodeToJsonElement(value.value).jsonObject)
            }
            (encoder as JsonEncoder).encodeJsonElement(result)
        }
    }
}

// New input blocks require nested source discriminators and explicit wire defaults.
private val blockJson = Json(messagesJson) {
    encodeDefaults = true
    explicitNulls = false
}

@Serializable
internal data class MessageUsage(
    @SerialName("input_tokens") val input: Long? = null,
    @SerialName("output_tokens") val output: Long? = null,
    @SerialName("cache_read_input_tokens") val reads: Long? = null,
    @SerialName("cache_creation_input_tokens") val writes: Long? = null,
) {
    // Each message_delta is a cumulative snapshot, possibly omitting the input counts.
    fun update(next: MessageUsage) = MessageUsage(
        next.input ?: input, next.output ?: output, next.reads ?: reads, next.writes ?: writes,
    )

    fun totals(): Usage? {
        if (input == null || output == null) return null
        val total = Math.addExact(Math.addExact(input, reads ?: 0L), writes ?: 0L)
        return Usage(total, output, reads, writes)
    }
}

@Serializable
internal sealed interface BlockDelta {
    @Serializable @SerialName("text_delta")
    data class Text(val text: String) : BlockDelta

    @Serializable @SerialName("thinking_delta")
    class Thinking(val thinking: String) : BlockDelta

    @Serializable @SerialName("signature_delta")
    class Signature(val signature: String) : BlockDelta

    @Serializable @SerialName("input_json_delta")
    data class Input(@SerialName("partial_json") val fragment: String) : BlockDelta

    @Serializable @SerialName("citations_delta")
    data object Citation : BlockDelta
}

@Serializable
internal sealed interface MessageEvent {
    @Serializable @SerialName("message_start")
    data class Start(val message: Header) : MessageEvent

    @Serializable
    data class Header(val usage: MessageUsage? = null)

    @Serializable @SerialName("content_block_start")
    data class BlockStart(val index: Int, @SerialName("content_block") val block: BlockPayload) : MessageEvent

    @Serializable @SerialName("content_block_delta")
    data class Delta(val index: Int, val delta: BlockDelta) : MessageEvent

    @Serializable @SerialName("content_block_stop")
    data class BlockStop(val index: Int) : MessageEvent

    @Serializable @SerialName("message_delta")
    data class Update(val delta: Status? = null, val usage: MessageUsage? = null) : MessageEvent

    @Serializable
    data class Status(@SerialName("stop_reason") val stopReason: String? = null)

    @Serializable @SerialName("message_stop")
    data object Stop : MessageEvent

    @Serializable
    data object Ignored : MessageEvent
}

internal enum class MessageStop(val wire: String, val reason: FinishReason) {
    EndTurn("end_turn", FinishReason.Stop),
    StopSequence("stop_sequence", FinishReason.Stop),
    ToolUse("tool_use", FinishReason.ToolCalls),
    MaxTokens("max_tokens", FinishReason.Length),
    ContextLimit("model_context_window_exceeded", FinishReason.Length),
    Refusal("refusal", FinishReason.Filtered),
}
