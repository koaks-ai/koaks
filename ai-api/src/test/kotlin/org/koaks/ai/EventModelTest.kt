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
    fun everyCollectionHasItsOwnAccumulator() = runBlocking<Unit> {
        val ready = CompletableDeferred<Unit>()
        var calls = 0
        val model = eventModel(ref) {
            val id = (++calls).toString()
            emit(ModelEvent.TextStart("t"))
            if (calls == 2) ready.complete(Unit)
            ready.await()
            emit(ModelEvent.TextEnd("t", id))
            ModelFinish(FinishReason.Stop, Usage(4, 1), "stop")
        }
        val stream = model.stream(request)
        assertEquals(0, calls)
        val batch = withTimeout(3_000) {
            List(2) { async { stream.toList() } }.map { it.await() }
        }
        assertEquals(setOf("1", "2"), batch.map { events ->
            assertEquals(3, events.size)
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
