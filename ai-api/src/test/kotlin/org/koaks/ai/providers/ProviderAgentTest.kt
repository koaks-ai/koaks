package org.koaks.ai.providers

import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.koaks.ai.*
import org.koaks.core.agent
import org.koaks.core.run
import org.koaks.core.stream
import org.koaks.framework.*
import org.koaks.runtime.*
import kotlin.test.*

class ProviderAgentTest {
    @Serializable
    private data class Save(val title: String)

    private val key = SessionKey(SessionOwner("tenant", "user"), "editor", "session")

    private class Editor(model: Model, key: SessionKey, approve: Boolean) {
        val store = InMemorySessionStore()
        val approvals = mutableListOf<String>()
        val writes = mutableListOf<String>()
        val assistant = agent(AgentRuntime(store)) {
            id = key.agentId
            sessionScope { key.owner }
            this.model = model
            limits { maxTurns = 3 }
            permissions {
                requireApproval("save")
                handler = { approvals.add(it.callId); approve }
            }
            tools {
                tool<Save>("save", "Save draft") { draft ->
                    writes.add(draft.title)
                    "private-output"
                }
            }
        }
    }

    @Test
    fun everyProtocolCommitsAPairThenReplaysTheSameSessionWithoutRepeatingTheWrite() = runBlocking<Unit> {
        for (name in protocols.keys) {
            TestServer { exchange, index ->
                exchange.reply(frames(name, if (index == 0) "save" else "answer"))
            }.use { server ->
                val editor = Editor(server.model(name), key, true)
                val events = editor.assistant.stream("save", key.sessionId).toList()
                val result = assertIs<ExecutionResult.Completed>(assertIs<ExecutionEnd>(events.last().payload).result)
                assertEquals(2, result.completedTurns)
                assertEquals("草稿已保存", result.text)
                assertEquals(60L, result.usage?.inputTokens)
                assertEquals(20L, result.usage?.outputTokens)
                assertEquals(1, events.count { it.payload is ToolStart })
                assertEquals(1, events.count { it.payload is ExecutionEnd })
                val payloads = events.map { it.payload }
                assertEquals(ToolInputStart("c1", "save"), payloads.filterIsInstance<ToolInputStart>().single())
                val fragments = payloads.filterIsInstance<ToolInputDelta>()
                assertTrue(fragments.all { it.callId == "c1" })
                assertEquals("""{"title":"Koaks"}""", fragments.joinToString("") { it.delta })
                assertEquals(ToolInputEnd("c1"), payloads.filterIsInstance<ToolInputEnd>().single())
                assertTrue(payloads.indexOf(ToolInputEnd("c1")) < payloads.indexOfFirst { it is ModelEnd })
                assertTrue(payloads.indexOfFirst { it is ModelEnd } < payloads.indexOfFirst { it is InteractionRequested })
                for (secret in listOf("private-marker", "private-output", "test-key", "Koaks")) {
                    assertFalse(secret in events.toString())
                }
                val turns = editor.store.load(key)!!.turns
                assertEquals(2, turns.size)
                val first = turns.first().output
                assertEquals("c1", assertIs<ToolCallBlock>(first.message.blocks.single()).callId)
                assertEquals(ToolResultBlock("c1", "private-output"), first.toolResults.single())
                assertEquals(2, server.requests.size)
                assertIs<ExecutionResult.Completed>(editor.assistant.run("continue", key.sessionId))
                assertEquals(3, server.requests.size)
                for (request in server.requests.drop(1)) {
                    assertTrue("private-output" in request.toString())
                    assertEquals(name != "chat", "private-marker" in request.toString())
                }
                assertEquals(listOf("c1"), editor.approvals)
                assertEquals(listOf("Koaks"), editor.writes)
            }
        }
    }

    @Test
    fun truncatedBrokenAndDuplicateCallsHaveNoSideEffects() = runBlocking<Unit> {
        for (name in protocols.keys) for (scenario in listOf("length", "broken", "duplicate")) {
            val data = if (scenario == "broken") frames(name, "save").dropLast(1) else frames(name, scenario)
            TestServer { exchange, _ -> exchange.reply(data) }.use { server ->
                val editor = Editor(server.model(name), key, true)
                val events = editor.assistant.stream("save", key.sessionId).toList()
                val result = assertIs<ExecutionEnd>(events.last().payload).result
                val modelEnd = events.map { it.payload }.filterIsInstance<ModelEnd>().single()
                if (scenario == "length") {
                    assertEquals(FinishReason.Length, assertIs<ExecutionResult.Incomplete>(result).reason)
                    assertEquals(ModelStatus.Incomplete, modelEnd.status)
                    assertEquals(FinishReason.Length, modelEnd.reason)
                } else {
                    assertIs<ExecutionResult.Failed>(result)
                    assertEquals(ModelEnd(ModelStatus.Failed), modelEnd)
                }
                assertEquals(0, result.completedTurns)
                assertTrue(events.none {
                    it.payload is ToolStart || it.payload is ToolEnd || it.payload is InteractionRequested
                })
                assertNull(editor.store.load(key))
                assertTrue(editor.approvals.isEmpty() && editor.writes.isEmpty())
                assertEquals(1, server.requests.size)
            }
        }
    }

    @Test
    fun malformedOrDeniedInputReturnsOneErrorByCallId() = runBlocking<Unit> {
        for (name in protocols.keys) for (invalid in listOf(false, true)) {
            val first = if (invalid) "invalid" else "save"
            TestServer { exchange, n -> exchange.reply(frames(name, if (n == 0) first else "answer")) }.use { server ->
                val editor = Editor(server.model(name), key, false)
                assertIs<ExecutionResult.Completed>(editor.assistant.run("save", key.sessionId))
                assertTrue(editor.writes.isEmpty())
                assertEquals(if (invalid) 0 else 1, editor.approvals.size)
                val error = editor.store.load(key)!!.turns.first().output.toolResults.single()
                assertTrue(error.isError)
                assertEquals("c1", error.callId)
                assertEquals(2, server.requests.size)
                assertTrue(error.text in server.requests.last().toString())
            }
        }
    }

    @Test
    fun collectorFailureEscapesTheHttpAndAgentLayers() = runBlocking<Unit> {
        for (name in protocols.keys) {
            TestServer { exchange, _ -> exchange.reply(frames(name, "answer")) }.use { server ->
                val editor = Editor(server.model(name), key, true)
                val failure = IllegalStateException("downstream failed")
                assertSame(failure, assertFailsWith<IllegalStateException> {
                    editor.assistant.stream("hello", key.sessionId).collect {
                        if (it.payload is TextDelta) throw failure
                    }
                })
                assertNull(editor.store.load(key))
                assertEquals(1, server.requests.size)
            }
        }
    }
}
