package org.koaks.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

class EventModelTest {
    private val ref = ModelRef("test", "echo", "script")
    private val request = ModelRequest(listOf(UserMessage("hello")))

    @Test
    fun oneCollectionAssemblesInterleavedBlocksAndForwardsTheirFinalValues() = runBlocking<Unit> {
        var collections = 0
        val call = ToolCallBlock("c", "read")
        val model = eventModel(ref) {
            collections++
            emit(ModelEvent.TextStart("t"))
            emit(ModelEvent.TextDelta("t", "a"))
            emit(ModelEvent.ToolCallStart("c", "read"))
            emit(ModelEvent.ReasoningStart("r"))
            emit(ModelEvent.ReasoningDelta("r", "sum"))
            emit(ModelEvent.TextDelta("t", "b"))
            emit(ModelEvent.ReasoningDelta("r", "mary"))
            endReasoning("r")
            emit(ModelEvent.ToolCallEnd(call))
            endText("t")
            ModelFinish(FinishReason.ToolCalls)
        }

        val content = mutableListOf<ModelEvent.Content>()
        val response = model.generate(request) { content += it }
        assertEquals(1, collections)
        assertEquals(
            listOf(ModelEvent.ReasoningEnd("r", "summary"), ModelEvent.ToolCallEnd(call), ModelEvent.TextEnd("t", "ab")),
            content.takeLast(3),
        )
        assertEquals(listOf(TextBlock("ab"), call, ReasoningBlock("summary")), response.message.blocks)
    }

    @Test
    fun explicitFinalTextReplacesDeltasEvenWhenEmpty() = runBlocking<Unit> {
        val model = eventModel(ref) {
            emit(ModelEvent.TextStart("t"))
            emit(ModelEvent.TextDelta("t", "draft"))
            endText("t", "")
            emit(ModelEvent.ReasoningStart("r"))
            emit(ModelEvent.ReasoningDelta("r", "draft"))
            endReasoning("r", "confirmed")
            ModelFinish(FinishReason.Stop)
        }
        val events = model.stream(request).toList()
        assertEquals(ModelEvent.TextEnd("t", ""), events[2])
        assertEquals(ModelEvent.ReasoningEnd("r", "confirmed"), events[5])
        val response = assertIs<ModelEvent.End>(events.last()).response
        assertEquals(listOf(TextBlock(""), ReasoningBlock("confirmed")), response.message.blocks)
    }

    @Test
    fun everyCollectionHasItsOwnAccumulator() = runBlocking<Unit> {
        val ready = CompletableDeferred<Unit>()
        var calls = 0
        val model = eventModel(ref) {
            val id = (++calls).toString()
            emit(ModelEvent.TextStart("t"))
            emit(ModelEvent.TextDelta("t", id))
            if (calls == 2) ready.complete(Unit)
            ready.await()
            endText("t")
            ModelFinish(FinishReason.Stop, Usage(4, 1), "stop")
        }
        val stream = model.stream(request)
        assertEquals(0, calls)
        val batch = withTimeout(3_000) {
            List(2) { async { stream.toList() } }.map { it.await() }
        }
        assertEquals(setOf("1", "2"), batch.map { events ->
            assertEquals(4, events.size)
            val response = assertIs<ModelEvent.End>(events.last()).response
            assertEquals(Usage(4, 1), response.usage)
            assertEquals("stop", response.rawFinish)
            response.message.text
        }.toSet())
        assertEquals("3", model.generate(request).message.text)
        assertEquals(3, calls)
        assertEquals(ref, model.ref)
    }

    @Test
    fun completeCallsGetOneOpeningBoundaryWithoutSyntheticFragments() = runBlocking<Unit> {
        val local = ToolCallBlock("a", "read")
        val hosted = ToolCallBlock("b", "search", executor = ToolExecutor.Provider)
        val result = ToolResultBlock("b", "found")
        val model = eventModel(ref) {
            emit(ModelEvent.ToolCallEnd(local))
            emit(ModelEvent.ToolCallEnd(hosted))
            emit(ModelEvent.ToolResult(result))
            ModelFinish(FinishReason.ToolCalls)
        }
        val expected = listOf(
            ModelEvent.ToolCallStart("a", "read", ToolExecutor.Local),
            ModelEvent.ToolCallEnd(local),
            ModelEvent.ToolCallStart("b", "search", ToolExecutor.Provider),
            ModelEvent.ToolCallEnd(hosted),
            ModelEvent.ToolResult(result),
        )
        val events = model.stream(request).toList()
        assertEquals(expected, events.dropLast(1))
        val response = assertIs<ModelEvent.End>(events.last()).response
        assertEquals(listOf(local, hosted, result), response.message.blocks)

        val seen = mutableListOf<ModelEvent.Content>()
        val generated = model.generate(request) { seen += it }
        assertEquals(expected, seen)
        assertEquals(response.message.blocks, generated.message.blocks)
    }

    @Test
    fun mismatchedExecutorIsRejectedBeforeDeliveringTheFragment() = runBlocking<Unit> {
        val start = ModelEvent.ToolCallStart("b", "search", ToolExecutor.Provider)
        val model = eventModel(ref) {
            emit(start)
            emit(ModelEvent.ToolCallDelta("b", "private", ToolExecutor.Local))
            ModelFinish(FinishReason.Stop)
        }
        val events = mutableListOf<ModelEvent>()
        assertFailsWith<ModelProtocolException> { model.stream(request).collect { events += it } }
        assertEquals(listOf<ModelEvent>(start), events)
    }

    @Test
    fun failuresAndCancellationAreNotConvertedToEnds() = runBlocking<Unit> {
        for (failure in listOf(CancellationException(), IllegalArgumentException())) {
            val seen = mutableListOf<ModelEvent>()
            val model = eventModel(ref) {
                emit(ModelEvent.TextStart("a"))
                throw failure
            }
            assertSame(failure, assertFailsWith<Exception> { model.stream(request).collect { seen.add(it) } })
            assertEquals(listOf<ModelEvent>(ModelEvent.TextStart("a")), seen)
            assertSame(failure, assertFailsWith<Exception> { model.generate(request) { throw failure } })
        }
    }
}
