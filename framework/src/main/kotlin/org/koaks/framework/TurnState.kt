package org.koaks.framework

import org.koaks.ai.AssistantMessage
import org.koaks.ai.Message
import org.koaks.ai.ModelRequest
import org.koaks.ai.ModelResponse
import org.koaks.ai.ToolResultBlock

/** One atomic unit for both the local working copy and session storage. */
class TurnOutput(val message: AssistantMessage, toolResults: List<ToolResultBlock> = emptyList()) {
    val toolResults: List<ToolResultBlock> = java.util.List.copyOf(toolResults)
    val messages: List<Message> = java.util.List.copyOf(listOf(message) + this.toolResults)
}

/** New for every candidate, including one skipped by a before hook. */
internal class TurnState(val historySize: Int) {
    private val context = mutableListOf<String>()
    private val tools = linkedMapOf<String, BoundTool>()
    private var historyStart = 0
    lateinit var candidate: ModelRequest
    var response: ModelResponse? = null
    var commitStatus = CommitStatus.NotCommitted
    var tool: ToolAttempt? = null
    val executed = mutableListOf<String>()
    var unknownCallId: String? = null
    val invalidInputs = mutableSetOf<String>()
    val results = mutableListOf<ToolResultBlock>()

    fun addContext(text: String) {
        check(!::candidate.isInitialized)
        if (text.isNotBlank()) context += text
    }

    fun bind(tool: BoundTool) {
        check(!::candidate.isInitialized)
        val name = tool.schema.name
        require(tools.putIfAbsent(name, tool) == null) { "Duplicate tool: $name" }
    }

    fun dropHistory(count: Int) {
        check(!::candidate.isInitialized)
        require(count in 0..historySize)
        historyStart = maxOf(historyStart, count)
    }

    fun assemble(messages: List<Message>) {
        val selected = messages.subList(historyStart, messages.size)
        candidate = ModelRequest(
            messages = java.util.List.copyOf(selected),
            instructions = context.joinToString("\n").ifEmpty { null },
            tools = java.util.List.copyOf(tools.values.map { it.schema }),
        )
    }

    fun tool(name: String): BoundTool? = tools[name]
}
