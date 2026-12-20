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

/** Ordered conversation messages and optional instructions for a single model call. */
data class ModelRequest(
    val messages: List<Message>,
    val instructions: String? = null,
    val tools: List<ToolSchema> = emptyList(),
    val maxOutputTokens: Int? = null,
)

/** One entry in the model-visible conversation history. */
sealed interface Message

/** Caller input as it appears in the conversation sent to the model. */
data class UserMessage(val text: String) : Message

/** A complete unit of assistant output, in the order it appeared in the response. */
sealed interface ContentBlock

/** Visible answer text included in [AssistantMessage.text]. */
data class TextBlock(val text: String) : ContentBlock

/** Only include reasoning the provider makes available for display, such as a summary. */
data class ReasoningBlock(val text: String) : ContentBlock

/** A snapshot of the completed output. Use [blocks] to retain the order of text and reasoning. */
class AssistantMessage(blocks: List<ContentBlock>) : Message {
    constructor(text: String) : this(listOf(TextBlock(text)))

    val blocks: List<ContentBlock> = java.util.List.copyOf(blocks)

    /** Concatenates visible text blocks in order, excluding reasoning. */
    val text: String get() = blocks.filterIsInstance<TextBlock>().joinToString("") { it.text }
}

/** The provider's finish signal mapped to the outcomes understood by the loop. */
enum class FinishReason { Stop, ToolCalls, Length, Filtered, Error, Unknown }

/** Token totals for one generation. Input includes cached tokens and output includes reasoning tokens. */
data class Usage(val inputTokens: Long, val outputTokens: Long) {
    init {
        require(inputTokens >= 0 && outputTokens >= 0) { "Negative token count" }
    }

    operator fun plus(other: Usage) = Usage(
        Math.addExact(inputTokens, other.inputTokens),
        Math.addExact(outputTokens, other.outputTokens),
    )
}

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
