package org.koaks.ai

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull

class ContinuationTest {
    @Test
    fun privateDataSurvivesWithoutVisibleTextAndOnlyTheOwningKeyCanReadIt() = runBlocking<Unit> {
        val key = ContinuationKey<String>()
        val other = ContinuationKey<String>()
        val ref = ModelRef("test", "id", "private")
        for (required in listOf(false, true)) {
            val data = key.bind("private-signature", required)
            val model = eventModel(ref) { ModelFinish(FinishReason.Stop, continuation = data) }
            val events = model.stream(ModelRequest(emptyList())).toList()
            val message = assertIs<ModelEvent.End>(events.single()).response.message
            assertEquals("", message.text)
            assertEquals("private-signature", key.read(message))
            assertFalse("private-signature" in "$events $message $data")
            assertNull(key.read(AssistantMessage(message.blocks)))
            if (required) assertFailsWith<ModelProtocolException> { other.read(message) }
            else assertNull(other.read(message))
        }
    }
}
