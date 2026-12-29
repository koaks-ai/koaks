package org.koaks.ai

import kotlinx.coroutines.flow.Flow

/** A configured model client. Keep request and decoding state local to each call. */
interface Model {
    val info: ModelInfo
    val ref: ModelRef get() = info.ref

    /**
     * Resolve the effective request without starting a generation. Policies can inspect the
     * result before sending it. Preparing an already resolved request must be idempotent.
     */
    fun prepare(request: ModelRequest): ModelRequest = request.resolve(info.limits)

    /**
     * Streams one generation. On normal completion, emit exactly one [ModelEvent.End] as the
     * last event, after incorporating any trailing usage data. Use [eventModel] for new adapters
     * so tool input boundaries and executor identities are consistent across protocols.
     */
    fun stream(request: ModelRequest): Flow<ModelEvent>

    /**
     * Collects [stream] once, forwards content to [onContent], and returns the response from
     * [ModelEvent.End] after the stream completes. Stream and callback exceptions propagate.
     *
     * @throws ModelProtocolException if the stream omits [ModelEvent.End] or emits anything after it.
     */
    suspend fun generate(
        request: ModelRequest,
        onContent: suspend (ModelEvent.Content) -> Unit = {},
    ): ModelResponse {
        var terminal: ModelResponse? = null
        stream(request).collect { event ->
            checkProtocol(terminal == null, "Unexpected event after model end")
            when (event) {
                is ModelEvent.Content -> onContent(event)
                is ModelEvent.End -> terminal = event.response
            }
        }
        return terminal ?: throw ModelProtocolException("Missing model end")
    }
}

/** [None] explicitly requests no reasoning on models that support it. */
enum class ReasoningEffort { None, Minimal, Low, Medium, High, XHigh, Max }

/**
 * Ordered conversation messages and optional instructions for a single model call.
 * [maxOutputTokens] can narrow the model's output limit for this request.
 * A null [reasoningEffort] inherits the model's configured effort.
 */
data class ModelRequest(
    val messages: List<Message>,
    val instructions: String? = null,
    val tools: List<ToolSchema> = emptyList(),
    val maxOutputTokens: Int? = null,
    val reasoningEffort: ReasoningEffort? = null,
)

internal fun ModelRequest.resolve(
    limits: ModelLimits,
    defaultEffort: ReasoningEffort? = null,
): ModelRequest {
    require(maxOutputTokens == null || maxOutputTokens > 0) { "Expected a positive output limit" }
    val limit = limits.maxOutputTokens
    val output = when {
        maxOutputTokens == null -> limit
        limit == null -> maxOutputTokens
        else -> minOf(maxOutputTokens, limit)
    }
    val effort = reasoningEffort ?: defaultEffort
    if (output == maxOutputTokens && effort == reasoningEffort) return this
    return copy(maxOutputTokens = output, reasoningEffort = effort)
}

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
