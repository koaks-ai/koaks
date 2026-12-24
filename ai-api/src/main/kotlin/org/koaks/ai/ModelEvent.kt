package org.koaks.ai

/**
 * Events for one model call. Blocks may interleave, so match fragments by `blockId`.
 * Each block's end event carries its full value, which can correct previously streamed deltas.
 * Only [End] terminates the whole generation.
 */
sealed interface ModelEvent {
    /** Model-level data. Tool inputs and results must stay out of public agent events. */
    sealed interface Content : ModelEvent

    data class TextStart(val blockId: String) : Content
    data class TextDelta(val blockId: String, val text: String) : Content
    data class TextEnd(val blockId: String, val text: String) : Content

    data class ImageStart(val blockId: String) : Content
    data class ImagePreview(val blockId: String, val index: Int, val image: ImageBlock) : Content
    data class ImageEnd(val blockId: String, val image: ImageBlock) : Content

    data class ReasoningStart(val blockId: String) : Content
    data class ReasoningDelta(val blockId: String, val text: String) : Content
    data class ReasoningEnd(val blockId: String, val text: String) : Content

    data class ToolInputStart(val callId: String, val name: String) : Content
    data class ToolInputDelta(val callId: String, val fragment: String) : Content
    data class ToolInputEnd(val callId: String) : Content
    data class ToolInputError(val callId: String, val name: String) : Content
    data class ToolCall(val call: ToolCallBlock) : Content
    data class ToolResult(val result: ToolResultBlock) : Content

    data class End(val response: ModelResponse) : ModelEvent
}

/**
 * Collects [Model.stream] once, forwards each content event to [onContent], and returns the
 * response after the stream completes. Exceptions from the stream or callback propagate.
 *
 * @throws ModelProtocolException if the stream omits [ModelEvent.End] or emits anything after it.
 */
suspend fun Model.generate(
    request: ModelRequest,
    onContent: suspend (ModelEvent.Content) -> Unit = {},
): ModelResponse {
    var terminal: ModelResponse? = null
    stream(request).collect { event ->
        // Keep collecting past End so a duplicate terminal frame cannot silently succeed.
        checkProtocol(terminal == null, "Unexpected event after model end")
        when (event) {
            is ModelEvent.Content -> onContent(event)
            is ModelEvent.End -> terminal = event.response
        }
    }
    return terminal ?: throw ModelProtocolException("Missing model end")
}
