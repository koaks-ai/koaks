package org.koaks.ai

import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class ModelTest {
    private val request = ModelRequest(listOf(UserMessage("hello")))
    private val end = ModelEvent.End(
        ModelResponse(
            AssistantMessage(listOf(TextBlock("a"), ReasoningBlock("summary"), TextBlock("b"))),
            FinishReason.Stop,
        )
    )

    private fun model(vararg events: ModelEvent) = object : Model {
        override val info = ModelInfo(ModelRef("test", "scripted", "local"))
        override fun stream(request: ModelRequest) = flowOf(*events)
    }

    @Test
    fun generateForwardsContentAndReturnsOnlyTheFinalResponse() = runBlocking {
        val delta = ModelEvent.TextDelta("t", "a")
        val received = mutableListOf<ModelEvent.Content>()
        val result = model(delta, end).generate(request) { received += it }

        assertEquals(listOf<ModelEvent.Content>(delta), received)
        assertSame(end.response, result)
        assertEquals("ab", result.message.text)
    }

    @Test
    fun generateWaitsForTheStreamToCompleteEvenAfterEnd() = runBlocking<Unit> {
        val failure = IllegalStateException("stream failed after end")
        val model = object : Model {
            override val info = ModelInfo(ModelRef("test", "scripted", "local"))
            override fun stream(request: ModelRequest) = flow {
                emit(end)
                throw failure
            }
        }
        assertSame(failure, assertFailsWith<IllegalStateException> { model.generate(request) })
    }

    @Test
    fun rejectsMissingDuplicateOrNonFinalEnd() = runBlocking<Unit> {
        assertFailsWith<ModelProtocolException> { model().generate(request) }
        assertFailsWith<ModelProtocolException> { model(end, end).generate(request) }
        assertFailsWith<ModelProtocolException> { model(end, ModelEvent.TextStart("t")).generate(request) }
    }
}
