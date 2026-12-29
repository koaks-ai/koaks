package org.koaks.framework

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentEventEmitterTest {
    @Test
    fun validatesApplicationEventsBeforeDelivery() = runBlocking<Unit> {
        val delivered = mutableListOf<Pair<Int?, EventPayload>>()
        val emitter = AgentEventEmitter({ turn, payload -> delivered += turn to payload }) { 2 }
        val events = emitter.events

        assertFailsWith<IllegalArgumentException> { events.progress("invalid", -1, 1) }
        assertFailsWith<IllegalArgumentException> { events.progress("invalid", total = -1) }
        assertFailsWith<IllegalArgumentException> { events.progress("invalid", 2, 1) }
        assertFailsWith<IllegalArgumentException> { events.emitCustom(" ") }
        assertTrue(delivered.isEmpty())

        events.progress("working", 1, 2)
        events.emitCustom("index.ready")
        assertEquals(listOf(null to ExecutionProgress("working", 1, 2), 2 to Custom("index.ready")), delivered)
    }

    @Test
    fun explicitArgumentAccessIsIndependentOfLogFormatting() {
        val delta = ToolInputDelta("id", "private fragment")
        assertEquals("private fragment", delta.delta)
        assertEquals("ToolInputDelta(callId=id, delta=<redacted>)", delta.toString())
        val event = AgentEvent(ExecutionRef("agent", "run"), 1, 1, delta.copy(delta = "another fragment"))
        assertFalse("another fragment" in event.toString())
    }
}
