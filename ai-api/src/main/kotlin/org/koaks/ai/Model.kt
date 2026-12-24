package org.koaks.ai

import kotlinx.coroutines.flow.Flow

/** Identifies the provider, model, and wire protocol. Keep credentials out of these fields. */
data class ModelRef(val provider: String, val id: String, val protocol: String)

/** A configured model client. Keep request and decoding state local to each call. */
interface Model {
    val ref: ModelRef

    /**
     * Streams one generation. On normal completion, emit exactly one [ModelEvent.End] as the
     * last event, after incorporating any trailing usage data. Use [generate] to collect the result.
     */
    fun stream(request: ModelRequest): Flow<ModelEvent>
}

/** [None] explicitly requests no reasoning on models that support it. */
enum class ReasoningEffort { None, Minimal, Low, Medium, High, XHigh, Max }

/**
 * Ordered conversation messages and optional instructions for a single model call.
 * A null [reasoningEffort] inherits the model default. It is independent of [maxOutputTokens].
 */
data class ModelRequest(
    val messages: List<Message>,
    val instructions: String? = null,
    val tools: List<ToolSchema> = emptyList(),
    val maxOutputTokens: Int? = null,
    val reasoningEffort: ReasoningEffort? = null,
)

/** The provider's finish signal mapped to the outcomes understood by the loop. */
enum class FinishReason { Stop, ToolCalls, Length, Filtered, Error, Unknown }

/**
 * Final response for one generation, including any partial output if generation stopped early.
 *
 * @property usage Provider-reported totals, or null when unavailable.
 * @property rawFinish Original provider value for diagnostics. Use [finish] for control flow.
 */
data class ModelResponse(
    val message: AssistantMessage,
    val finish: FinishReason,
    val usage: Usage? = null,
    val rawFinish: String? = null,
)
