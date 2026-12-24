package org.koaks.ai

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ResponseFoldTest {
    private fun response(vararg events: ModelEvent.Content, finish: FinishReason = FinishReason.Stop) =
        ResponseFold().apply { events.forEach(::accept) }.complete(ModelFinish(finish))

    @Test
    fun correctedTextAndInterleavedCallsKeepFirstPosition() {
        val second = ToolCallBlock("b", "save")
        val result = response(
            ModelEvent.TextStart("a"),
            ModelEvent.TextDelta("a", "stale"),
            ModelEvent.ToolInputStart("a", "find"),
            ModelEvent.ReasoningStart("r"),
            ModelEvent.ToolInputStart("b", "save"),
            ModelEvent.ToolInputEnd("b"),
            ModelEvent.ToolCall(second),
            ModelEvent.ReasoningEnd("r", "summary"),
            ModelEvent.TextStart("b"),
            ModelEvent.TextEnd("b", "!"),
            ModelEvent.ToolInputDelta("a", "{"),
            ModelEvent.ToolInputEnd("a"),
            ModelEvent.ToolInputError("a", "find"),
            ModelEvent.TextEnd("a", "correct"),
            finish = FinishReason.ToolCalls,
        )
        assertEquals("correct!", result.message.text)
        assertEquals(
            listOf(TextBlock("correct"), ToolCallBlock("a", "find", null), ReasoningBlock("summary"), second, TextBlock("!")),
            result.message.blocks,
        )
    }

    @Test
    fun truncationPreservesPartialTextWithoutInventingCalls() {
        val result = response(
            ModelEvent.TextStart("t"),
            ModelEvent.TextDelta("t", "partial"),
            ModelEvent.ToolInputStart("a", "save"),
            finish = FinishReason.Length,
        )
        assertEquals(listOf<ContentBlock>(TextBlock("partial")), result.message.blocks)
    }

    @Test
    fun hostedResultsAndMalformedStreams() {
        val call = ModelEvent.ToolCall(ToolCallBlock("a", "search", executor = ToolExecutor.Provider))
        val result = ModelEvent.ToolResult(ToolResultBlock("a", "ok"))
        assertEquals(listOf<ContentBlock>(call.call, result.result), response(call, result).message.blocks)
        assertFailsWith<ModelProtocolException> { response(call, result, result) }
        assertFailsWith<ModelProtocolException> { response(call, call) }
        assertFailsWith<ModelProtocolException> { response(result) }
        assertFailsWith<ModelProtocolException> { response(ModelEvent.TextStart("a")) }
        assertFailsWith<ModelProtocolException> { response(ModelEvent.ToolInputEnd("a")) }
        assertFailsWith<ModelProtocolException> { response(finish = FinishReason.ToolCalls) }
        assertFailsWith<ModelProtocolException> { response(ModelEvent.ToolCall(ToolCallBlock("c", "save"))) }
    }
}
