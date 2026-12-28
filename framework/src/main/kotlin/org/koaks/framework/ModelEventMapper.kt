package org.koaks.framework

import org.koaks.ai.FinishReason
import org.koaks.ai.ModelEvent
import org.koaks.ai.ModelResponse
import org.koaks.ai.ToolExecutor

/** Map one normalized model event. Hosted calls and their results stay in the model layer. */
internal fun ModelEvent.Content.toAgentPayload(): EventPayload? = when (this) {
    is ModelEvent.TextStart -> TextStart(blockId)
    is ModelEvent.TextDelta -> TextDelta(blockId, text)
    is ModelEvent.TextEnd -> TextEnd(blockId, text)
    is ModelEvent.ReasoningStart -> ReasoningStart(blockId)
    is ModelEvent.ReasoningDelta -> ReasoningDelta(blockId, text)
    is ModelEvent.ReasoningEnd -> ReasoningEnd(blockId, text)
    is ModelEvent.ImageStart -> ImageStart(blockId)
    is ModelEvent.ImagePreview -> ImagePreview(blockId, index, image)
    is ModelEvent.ImageEnd -> ImageEnd(blockId, image)
    is ModelEvent.ToolCallStart -> if (executor == ToolExecutor.Local) ToolInputStart(callId, name) else null
    is ModelEvent.ToolCallDelta -> if (executor == ToolExecutor.Local) ToolInputDelta(callId, fragment) else null
    is ModelEvent.ToolCallEnd -> if (call.executor == ToolExecutor.Local) ToolInputEnd(call.callId) else null
    is ModelEvent.ToolResult -> null
}

internal fun ModelResponse.endEvent(): ModelEnd {
    val status = when (finish) {
        FinishReason.Stop, FinishReason.ToolCalls -> ModelStatus.Completed
        FinishReason.Length, FinishReason.Filtered, FinishReason.Unknown -> ModelStatus.Incomplete
        FinishReason.Error -> ModelStatus.Failed
    }
    return ModelEnd(status, finish, usage)
}
