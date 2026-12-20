package org.koaks.ai

/** A tool advertised to the model. [parameters] is a JSON Schema encoded as a string. */
data class ToolSchema(
    val name: String,
    val description: String,
    val parameters: String = """{"type":"object","properties":{},"additionalProperties":false}""",
) {
    init { require(name.isNotBlank()) { "A tool name is required" } }
}

/** The trusted adapter determines who executes a call, independently of the model's arguments. */
enum class ToolExecutor { Local, Provider }

/**
 * A call in the final assistant message. [input] holds the complete JSON argument object.
 * Use null for a malformed input that can still be paired with a tool error via [callId].
 */
data class ToolCallBlock(
    val callId: String,
    val name: String,
    val input: String? = "{}",
    val executor: ToolExecutor = ToolExecutor.Local,
) : ContentBlock

/**
 * A provider result stays inside the assistant message. A local result follows it as a
 * separate conversation message. Both refer to a call in the same turn.
 */
data class ToolResultBlock(val callId: String, val text: String, val isError: Boolean = false) :
    ContentBlock, Message
