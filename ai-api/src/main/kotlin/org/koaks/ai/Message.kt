package org.koaks.ai

/** One entry in the model-visible conversation history. */
sealed interface Message

/** User content excludes private reasoning and tool calls. */
sealed interface InputBlock

/** Ordered text and attachments. [text] is only the text projection of this message. */
class UserMessage(blocks: List<InputBlock>) : Message {
    constructor(text: String) : this(listOf(TextBlock(text)))
    constructor(vararg blocks: InputBlock) : this(blocks.asList())

    val blocks: List<InputBlock> = java.util.List.copyOf(blocks)
    val text: String get() = blocks.filterIsInstance<TextBlock>().joinToString("") { it.text }

    init { require(this.blocks.isNotEmpty()) { "A user message needs at least one block" } }

    override fun equals(other: Any?): Boolean = other is UserMessage && blocks == other.blocks
    override fun hashCode(): Int = blocks.hashCode()
}

/** A complete unit of assistant output, in the order it appeared in the response. */
sealed interface ContentBlock

/** Visible answer text included in [AssistantMessage.text]. */
data class TextBlock(val text: String) : ContentBlock, InputBlock

/** Only include reasoning the provider makes available for display, such as a summary. */
data class ReasoningBlock(val text: String) : ContentBlock

/** A snapshot of the completed output. Use [blocks] to retain the order of text and reasoning. */
class AssistantMessage internal constructor(
    blocks: List<ContentBlock>,
    internal val continuation: ModelContinuation?,
) : Message {
    constructor(blocks: List<ContentBlock>) : this(blocks, null)
    constructor(text: String) : this(listOf(TextBlock(text)))

    val blocks: List<ContentBlock> = java.util.List.copyOf(blocks)

    /** Concatenates visible text blocks in order, excluding reasoning. */
    val text: String get() = blocks.filterIsInstance<TextBlock>().joinToString("") { it.text }
    val images: List<ImageBlock> get() = blocks.filterIsInstance<ImageBlock>()
}
