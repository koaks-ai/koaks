package org.koaks.ai

/** Positions are reserved on first sight, including calls whose arguments finish out of order. */
internal class ResponseFold {
    private val blocks = mutableListOf<ContentBlock?>()
    private val text = mutableMapOf<String, TextSlot>()
    private val images = mutableMapOf<String, Int>()
    private val inputs = mutableMapOf<String, InputSlot>()
    private val calls = mutableMapOf<String, ToolExecutor>()
    private val results = mutableSetOf<String>()

    private class TextSlot(val index: Int, val reasoning: Boolean) {
        val buffer = StringBuilder()
        fun block(value: String): ContentBlock = if (reasoning) ReasoningBlock(value) else TextBlock(value)
    }

    private class InputSlot(val index: Int, val name: String, var closed: Boolean = false)

    private fun reserve(): Int = blocks.size.also { blocks.add(null) }

    fun accept(event: ModelEvent.Content) {
        when (event) {
            is ModelEvent.TextStart -> start(event.blockId, false)
            is ModelEvent.ReasoningStart -> start(event.blockId, true)
            is ModelEvent.TextDelta -> slot(event.blockId, false).buffer.append(event.text)
            is ModelEvent.ReasoningDelta -> slot(event.blockId, true).buffer.append(event.text)
            is ModelEvent.TextEnd -> end(event.blockId, false, event.text)
            is ModelEvent.ReasoningEnd -> end(event.blockId, true, event.text)
            is ModelEvent.ImageStart -> {
                checkNewId(event.blockId)
                images[event.blockId] = reserve()
            }
            is ModelEvent.ImagePreview -> {
                imageSlot(event.blockId)
                checkProtocol(event.index >= 0, "Invalid image preview index")
            }
            is ModelEvent.ImageEnd -> blocks[imageSlot(event.blockId)] = event.image
            is ModelEvent.ToolInputStart -> {
                val id = event.callId
                checkProtocol(id.isNotBlank() && id !in inputs && id !in calls, "Invalid tool input id")
                inputs[id] = InputSlot(reserve(), event.name)
            }
            is ModelEvent.ToolInputDelta -> input(event.callId)
            is ModelEvent.ToolInputEnd -> input(event.callId).closed = true
            is ModelEvent.ToolInputError -> call(ToolCallBlock(event.callId, event.name, input = null))
            is ModelEvent.ToolCall -> call(event.call)
            is ModelEvent.ToolResult -> {
                val id = event.result.callId
                checkProtocol(calls[id] == ToolExecutor.Provider && results.add(id), "Unpaired provider result")
                blocks.add(event.result)
            }
        }
    }

    private fun imageSlot(id: String): Int {
        val index = images[id] ?: throw ModelProtocolException("Missing image start")
        checkProtocol(blocks[index] == null, "Image already completed")
        return index
    }

    private fun checkNewId(id: String) {
        checkProtocol(id.isNotBlank() && id !in text && id !in images, "Duplicate or blank block id")
    }

    private fun start(id: String, reasoning: Boolean) {
        checkNewId(id)
        text[id] = TextSlot(reserve(), reasoning)
    }

    private fun slot(id: String, reasoning: Boolean): TextSlot {
        val slot = text[id] ?: throw ModelProtocolException("Missing block start")
        checkProtocol(slot.reasoning == reasoning && blocks[slot.index] == null, "Invalid block event")
        return slot
    }

    private fun end(id: String, reasoning: Boolean, value: String) {
        val slot = slot(id, reasoning)
        blocks[slot.index] = slot.block(value)
        slot.buffer.clear()
    }

    private fun input(id: String): InputSlot {
        val slot = inputs[id] ?: throw ModelProtocolException("Missing tool input start")
        checkProtocol(!slot.closed, "Unexpected event after tool input end")
        return slot
    }

    private fun call(call: ToolCallBlock) {
        val id = call.callId
        checkProtocol(id.isNotBlank() && id !in calls && call.name.isNotBlank(), "Invalid tool call")
        val slot = inputs.remove(id)
        if (slot != null) {
            checkProtocol(slot.closed && slot.name == call.name, "Inconsistent tool input")
        }
        blocks[slot?.index ?: reserve()] = call
        calls[id] = call.executor
    }

    fun complete(status: ModelFinish): ModelResponse {
        val success = status.finish == FinishReason.Stop || status.finish == FinishReason.ToolCalls
        if (success) {
            checkProtocol(blocks.none { it == null }, "Unfinished content in successful response")
            val pending = ToolExecutor.Local in calls.values
            checkProtocol((status.finish == FinishReason.ToolCalls) == pending, "Inconsistent finish reason")
        } else {
            // Only keep displayable partial content. Unconfirmed input fragments are not calls.
            for (slot in text.values) {
                if (blocks[slot.index] == null) blocks[slot.index] = slot.block(slot.buffer.toString())
            }
        }
        return ModelResponse(
            AssistantMessage(blocks.filterNotNull(), status.continuation),
            status.finish,
            status.usage,
            status.rawFinish,
        )
    }
}
