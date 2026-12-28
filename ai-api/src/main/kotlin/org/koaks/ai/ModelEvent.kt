package org.koaks.ai

/** One generation. Content can interleave. Only [End] terminates the entire stream. */
sealed interface ModelEvent {
    /** Events delivered to the content callback of [Model.generate]. */
    sealed interface Content : ModelEvent

    data class TextStart(val blockId: String) : Content
    data class TextDelta(val blockId: String, val text: String) : Content

    /** The full text can correct previously streamed deltas. */
    data class TextEnd(val blockId: String, val text: String) : Content

    /** Only reasoning that the provider makes available for display. */
    data class ReasoningStart(val blockId: String) : Content
    data class ReasoningDelta(val blockId: String, val text: String) : Content
    data class ReasoningEnd(val blockId: String, val text: String) : Content

    data class ImageStart(val blockId: String) : Content

    /** A preview is transient. Only the confirmed [ImageEnd] image enters the assistant message. */
    data class ImagePreview(val blockId: String, val index: Int, val image: ImageBlock) : Content
    data class ImageEnd(val blockId: String, val image: ImageBlock) : Content

    /** The executor is known before any argument fragments arrive. */
    data class ToolCallStart(val callId: String, val name: String, val executor: ToolExecutor = ToolExecutor.Local) :
        Content

    /** Each fragment identifies its executor so consumers can filter it independently. */
    data class ToolCallDelta(val callId: String, val fragment: String, val executor: ToolExecutor) : Content

    /** [eventModel] supplies a missing [ToolCallStart]. A malformed local input has `call.input == null`. */
    data class ToolCallEnd(val call: ToolCallBlock) : Content

    /** Result of a provider-executed call. */
    data class ToolResult(val result: ToolResultBlock) : Content

    /** The single final response, including the assembled message, finish reason and usage. */
    data class End(val response: ModelResponse) : ModelEvent
}
