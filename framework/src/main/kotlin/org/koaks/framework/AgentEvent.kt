package org.koaks.framework

import org.koaks.ai.FinishReason
import org.koaks.ai.ImageBlock
import org.koaks.ai.ModelEvent
import org.koaks.ai.Usage

/**
 * A public event in one execution. Use `source.executionId` and [seq] together to identify it.
 *
 * @property seq Delivery order starting at one, independent of session versions.
 * @property turn One-based turn number, or null for execution-level events.
 */
data class AgentEvent(
    val source: ExecutionRef,
    val seq: Long,
    val turn: Int?,
    val payload: EventPayload,
)

/** Match this value to handle both lifecycle events and incremental content. */
sealed interface EventPayload

/** [Start] precedes session acquisition. [End] carries the final result, including a busy-session failure. */
object Execution {
    data object Start : EventPayload
    data class End(val result: ExecutionResult) : EventPayload
}

/** Events for a turn that passed its pre-call checks. A skipped candidate emits no turn events. */
object Turn {
    data object Start : EventPayload

    /** The model stream ended with a valid response. The commit outcome is still pending. */
    data class ModelEnd(val reason: FinishReason) : EventPayload

    /** Reports the turn outcome and commit status after the turn hooks have unwound. */
    data class End(val status: TurnStatus, val commitStatus: CommitStatus, val usage: Usage?) : EventPayload
}

/**
 * Group fragments by execution, turn, and block ID. Append [Delta] for live display,
 * then replace the block with the full text from [End] to avoid duplicating the answer.
 */
object Text {
    data class Start(val blockId: String) : EventPayload
    data class Delta(val blockId: String, val text: String) : EventPayload
    data class End(val blockId: String, val text: String) : EventPayload
}

/** Generated output only. Previews are transient and are replaced by the completed image. */
object Image {
    data class Start(val blockId: String) : EventPayload
    data class Preview(val blockId: String, val index: Int, val image: ImageBlock) : EventPayload
    data class End(val blockId: String, val image: ImageBlock) : EventPayload
}

/** Public reasoning follows the same block protocol as [Text] and may be absent. */
object Reasoning {
    data class Start(val blockId: String) : EventPayload
    data class Delta(val blockId: String, val text: String) : EventPayload
    data class End(val blockId: String, val text: String) : EventPayload
}

/** Public tool events omit arguments, credentials and result text. */
object Tool {
    data class Requested(val callId: String, val name: String) : EventPayload
    data class Invalid(val callId: String, val reason: String) : EventPayload
    data class Denied(val callId: String, val reason: String) : EventPayload
    data class Start(val callId: String, val name: String) : EventPayload
    data class Progress(val callId: String, val summary: String) : EventPayload
    data class End(val callId: String, val status: ToolStatus) : EventPayload
}

/** Observers can display this notification. The configured handler alone makes the decision. */
object Approval {
    data class Requested(val callId: String, val name: String) : EventPayload
}

// Map each public field explicitly so provider-specific data stays inside the model layer.
internal fun ModelEvent.Content.toPayload(): EventPayload? = when (this) {
    is ModelEvent.TextStart -> Text.Start(blockId)
    is ModelEvent.TextDelta -> Text.Delta(blockId, text)
    is ModelEvent.TextEnd -> Text.End(blockId, text)
    is ModelEvent.ImageStart -> Image.Start(blockId)
    is ModelEvent.ImagePreview -> Image.Preview(blockId, index, image)
    is ModelEvent.ImageEnd -> Image.End(blockId, image)
    is ModelEvent.ReasoningStart -> Reasoning.Start(blockId)
    is ModelEvent.ReasoningDelta -> Reasoning.Delta(blockId, text)
    is ModelEvent.ReasoningEnd -> Reasoning.End(blockId, text)
    is ModelEvent.ToolInputStart, is ModelEvent.ToolInputDelta, is ModelEvent.ToolInputEnd,
    is ModelEvent.ToolInputError, is ModelEvent.ToolCall, is ModelEvent.ToolResult -> null
}
