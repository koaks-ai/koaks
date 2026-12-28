package org.koaks.framework

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import org.koaks.ai.FinishReason
import org.koaks.ai.ImageBlock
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

/** Emitted before session acquisition. */
data object ExecutionStart : EventPayload
data class ExecutionProgress(val summary: String, val completed: Int? = null, val total: Int? = null) : EventPayload

/** Carries the final result, including a busy-session failure. */
data class ExecutionEnd(val result: ExecutionResult) : EventPayload

/** A turn starts only after it passes its pre-call checks. */
data object TurnStart : EventPayload

/** Reports the turn outcome and commit status after the turn hooks have unwound. */
data class TurnEnd(val status: TurnStatus, val commitStatus: CommitStatus, val usage: Usage?) : EventPayload

enum class ModelStatus { Completed, Incomplete, Failed }

data class ModelStart(val provider: String, val modelId: String) : EventPayload

/** A failed stream can have no valid finish signal. Usage is also included in [TurnEnd]. */
data class ModelEnd(val status: ModelStatus, val reason: FinishReason? = null, val usage: Usage? = null) : EventPayload

/** Metadata about the actual request, without instructions, retrieved text or message bodies. */
data class ContextInjected(val source: String, val count: Int, val estimatedTokens: Long? = null) : EventPayload
data class ContextTrimmed(val removedMessages: Int, val remainingMessages: Int, val reason: String? = null) : EventPayload

/**
 * Group fragments by execution, turn, and block ID. Append [TextDelta] for live display,
 * then replace the block with the full text from [TextEnd] to avoid duplicating the answer.
 */
data class TextStart(val blockId: String) : EventPayload
data class TextDelta(val blockId: String, val text: String) : EventPayload
data class TextEnd(val blockId: String, val text: String) : EventPayload

/** Generated output only. Previews are transient and are replaced by the completed image. */
data class ImageStart(val blockId: String) : EventPayload
data class ImagePreview(val blockId: String, val index: Int, val image: ImageBlock) : EventPayload
data class ImageEnd(val blockId: String, val image: ImageBlock) : EventPayload

/** Public reasoning follows the same block protocol as [TextStart] and may be absent. */
data class ReasoningStart(val blockId: String) : EventPayload
data class ReasoningDelta(val blockId: String, val text: String) : EventPayload
data class ReasoningEnd(val blockId: String, val text: String) : EventPayload

/** The model is generating arguments. Only [ToolStart] marks entry into local tool execution. */
data class ToolInputStart(val callId: String, val name: String) : EventPayload

/** Raw, possibly incomplete JSON. Redact before logging or forwarding outside the application. */
data class ToolInputDelta(override val callId: String, val delta: String) : EventPayload, RedactedToolInput()

/** Closes the argument stream. Validation and authorization may still fail. */
data class ToolInputEnd(val callId: String) : EventPayload

data class ToolStart(val callId: String, val name: String) : EventPayload
data class ToolProgress(val callId: String, val summary: String) : EventPayload

/** Skipped calls have no [ToolStart]. Only public reason codes belong here. */
data class ToolEnd(val status: ToolStatus, val callId: String, val name: String, val reason: String? = null) : EventPayload

/** Answered includes a negative answer. The tool events report the authorization outcome. */
enum class InteractionStatus { Answered, TimedOut, Failed }

/** Approval notifications carry neither the response nor the authority to resume execution. */
data class InteractionRequested(val interactionId: String, val callId: String, val name: String) : EventPayload
data class InteractionResolved(val interactionId: String, val callId: String, val status: InteractionStatus) : EventPayload

/** Application-defined public data. Use a namespaced name such as "retrieval.completed". */
data class Custom(val name: String, val data: JsonElement = JsonNull) : EventPayload
