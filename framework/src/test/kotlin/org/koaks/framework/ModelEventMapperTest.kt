package org.koaks.framework

import org.koaks.ai.ImageBlock
import org.koaks.ai.MediaSource
import org.koaks.ai.ModelEvent
import org.koaks.ai.ToolCallBlock
import org.koaks.ai.ToolExecutor
import org.koaks.ai.ToolResultBlock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ModelEventMapperTest {
    @Test
    fun contentEventsKeepTheirBlockIdsAndValuesAcrossLayers() {
        val preview = ImageBlock(MediaSource.FileId("preview"))
        val image = ImageBlock(MediaSource.FileId("final"))
        val mappings = listOf(
            ModelEvent.TextStart("t") to TextStart("t"),
            ModelEvent.TextDelta("t", "a") to TextDelta("t", "a"),
            ModelEvent.TextEnd("t", "answer") to TextEnd("t", "answer"),
            ModelEvent.ReasoningStart("r") to ReasoningStart("r"),
            ModelEvent.ReasoningDelta("r", "s") to ReasoningDelta("r", "s"),
            ModelEvent.ReasoningEnd("r", "summary") to ReasoningEnd("r", "summary"),
            ModelEvent.ImageStart("i") to ImageStart("i"),
            ModelEvent.ImagePreview("i", 2, preview) to ImagePreview("i", 2, preview),
            ModelEvent.ImageEnd("i", image) to ImageEnd("i", image),
        )
        for ((event, payload) in mappings) assertEquals(payload, event.toAgentPayload())
    }

    @Test
    fun eachLocalEventMapsIndependentlyOfOrderAndPriorCalls() {
        val fragment = ModelEvent.ToolCallDelta("a", "{", ToolExecutor.Local)
        val end = ModelEvent.ToolCallEnd(ToolCallBlock("a", "read"))

        assertEquals(ToolInputDelta("a", "{"), fragment.toAgentPayload())
        assertEquals(ToolInputEnd("a"), end.toAgentPayload())
        assertEquals(ToolInputStart("a", "read"), ModelEvent.ToolCallStart("a", "read").toAgentPayload())
        assertEquals(ToolInputEnd("a"), end.toAgentPayload())
        assertEquals(ToolInputDelta("a", "{"), fragment.toAgentPayload())
    }

    @Test
    fun hostedCallsAndTheirResultsHaveNoPublicToolPayloads() {
        val call = ToolCallBlock("c", "read", executor = ToolExecutor.Provider)
        assertNull(ModelEvent.ToolCallDelta("c", "private input", ToolExecutor.Provider).toAgentPayload())
        assertNull(ModelEvent.ToolCallStart("c", "read", ToolExecutor.Provider).toAgentPayload())
        assertNull(ModelEvent.ToolCallEnd(call).toAgentPayload())
        assertNull(ModelEvent.ToolResult(ToolResultBlock("c", "private output")).toAgentPayload())
    }
}
