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
            ModelEvent.ToolCallStart("a", "find"),
            ModelEvent.ReasoningStart("r"),
            ModelEvent.ToolCallStart("b", "save"),
            ModelEvent.ToolCallEnd(second),
            ModelEvent.ReasoningEnd("r", "summary"),
            ModelEvent.TextStart("b"),
            ModelEvent.TextEnd("b", "!"),
            ModelEvent.ToolCallDelta("a", "{", ToolExecutor.Local),
            ModelEvent.ToolCallEnd(ToolCallBlock("a", "find", input = null)),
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
    fun toolCallEndSuppliesTheAuthoritativeInputAndClosesItsSlot() {
        val start = ModelEvent.ToolCallStart("a", "save")
        val delta = ModelEvent.ToolCallDelta("a", """{"draft":"old"}""", ToolExecutor.Local)
        val call = ToolCallBlock("a", "save", """{"draft":"new"}""")
        val end = ModelEvent.ToolCallEnd(call)
        assertEquals(call, response(start, delta, end, finish = FinishReason.ToolCalls).message.blocks.single())
        assertEquals(call, response(end, finish = FinishReason.ToolCalls).message.blocks.single())
        assertFailsWith<ModelProtocolException> {
            response(start, end, delta, finish = FinishReason.ToolCalls)
        }
        assertFailsWith<ModelProtocolException> {
            response(start, ModelEvent.ToolCallEnd(call.copy(name = "other")), finish = FinishReason.ToolCalls)
        }
        assertFailsWith<ModelProtocolException> {
            response(ModelEvent.ToolCallEnd(call.copy(input = null, executor = ToolExecutor.Provider)))
        }
    }

    @Test
    fun truncationPreservesPartialTextWithoutInventingCalls() {
        val result = response(
            ModelEvent.TextStart("t"),
            ModelEvent.TextDelta("t", "partial"),
            ModelEvent.ToolCallStart("a", "save"),
            finish = FinishReason.Length,
        )
        assertEquals(listOf<ContentBlock>(TextBlock("partial")), result.message.blocks)
    }

    @Test
    fun hostedResultsAndMalformedStreams() {
        val call = ModelEvent.ToolCallEnd(ToolCallBlock("a", "search", executor = ToolExecutor.Provider))
        val result = ModelEvent.ToolResult(ToolResultBlock("a", "ok"))
        assertEquals(listOf<ContentBlock>(call.call, result.result), response(call, result).message.blocks)
        assertFailsWith<ModelProtocolException> {
            response(ModelEvent.ToolCallStart("a", "search"), call, result)
        }
        assertFailsWith<ModelProtocolException> { response(call, result, result) }
        assertFailsWith<ModelProtocolException> { response(call, call) }
        assertFailsWith<ModelProtocolException> { response(result) }
        assertFailsWith<ModelProtocolException> { response(ModelEvent.TextStart("a")) }
        assertFailsWith<ModelProtocolException> { response(ModelEvent.ToolCallDelta("a", "{}", ToolExecutor.Local)) }
        assertFailsWith<ModelProtocolException> { response(finish = FinishReason.ToolCalls) }
        assertFailsWith<ModelProtocolException> { response(ModelEvent.ToolCallEnd(ToolCallBlock("c", "save"))) }
    }
}
