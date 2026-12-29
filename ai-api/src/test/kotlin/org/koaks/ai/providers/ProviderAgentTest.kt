package org.koaks.ai.providers

import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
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

    @Test
    fun hooksAndHttpSeeTheSameModelAndEffectiveOutputLimit() = runBlocking<Unit> {
        TestServer { exchange, _ -> exchange.reply(frames("responses", "answer")) }.use { server ->
            val client = OpenAI("test-key", server.url, server.client, providerId = "internal")
            val llm = client.responses("demo") {
                limits = ModelLimits(contextWindow = 1_000, maxInputTokens = 980, maxOutputTokens = 300)
                capabilities = ModelCapabilities(
                    input = setOf(Modality.Text), output = setOf(Modality.Text),
                    reasoningEfforts = setOf(ReasoningEffort.Low, ReasoningEffort.High),
                )
                reasoningEffort = ReasoningEffort.High
            }
            val snapshots = mutableListOf<ExecutionContext>()
            var estimated: ModelRequest? = null
            val assistant = agent {
                model = llm
                limits {
                    maxTotalTokens = 100
                    estimateInputTokens = { estimated = it; 30L }
                }
                hooks {
                    onExecution { before { snapshots += it.context.execution } }
                    onTurn { before { snapshots += it.context.execution } }
                    onModel {
                        before { call ->
                            assertEquals(300, call.request.maxOutputTokens)
                            assertEquals(ReasoningEffort.High, call.request.reasoningEffort)
                            call.request = call.request.copy(
                                instructions = "Answer briefly.",
                                maxOutputTokens = 60,
                                reasoningEffort = ReasoningEffort.Low,
                            )
                        }
                    }
                    onModel {
                        before {
                            val limits = it.context.execution.model.limits
                            assertEquals(940, limits.contextWindow!! - it.request.maxOutputTokens!!)
                            assertEquals(ReasoningEffort.Low, it.request.reasoningEffort)
                        }
                        after { snapshots += it.context.execution }
                    }
                }
            }
            val events = assistant.use { it.stream("hello").toList() }
            assertIs<ExecutionResult.Completed>(assertIs<ExecutionEnd>(events.last().payload).result)
            assertEquals(ModelStart("internal", "demo"), events.map { it.payload }.filterIsInstance<ModelStart>().single())
            assertEquals(3, snapshots.size)
            snapshots.forEach { assertSame(llm.info, it.model) }
            assertTrue(snapshots.take(2).all { it.request == null })
            val frozen = assertNotNull(snapshots.last().request)
            assertEquals(frozen, estimated)
            assertEquals(60, frozen.maxOutputTokens)
            assertEquals(ReasoningEffort.Low, frozen.reasoningEffort)
            val body = server.requests.single()
            assertEquals(JsonPrimitive("Answer briefly."), body["instructions"])
            assertEquals(JsonPrimitive(frozen.maxOutputTokens), body["max_output_tokens"])
            assertEquals(JsonPrimitive("low"), body.getValue("reasoning").jsonObject["effort"])
        }
    }

    @Test
    fun messagesAcceptsAnOutputBudgetWhenModelCapacityIsUnknown() = runBlocking<Unit> {
        TestServer { exchange, _ -> exchange.reply(frames("messages", "answer")) }.use { server ->
            val llm = Anthropic("test-key", server.url, server.client).messages("demo")
            val noLimit = agent { model = llm }.use { it.run("hello") }
            assertEquals("unsupported_input", assertIs<ExecutionResult.Failed>(noLimit).reason)
            assertTrue(server.requests.isEmpty())

            val assistant = agent {
                model = llm
                limits {
                    maxTotalTokens = 100
                    estimateInputTokens = { 30L }
                }
            }
            assertIs<ExecutionResult.Completed>(assistant.use { it.run("hello") })
            assertEquals(JsonPrimitive(70), server.requests.single()["max_tokens"])
            assertNull(llm.info.limits.maxOutputTokens)
        }
    }

    private class Editor(model: Model, key: SessionKey) {
        val store = InMemorySessionStore()
        val writes = mutableListOf<String>()
        val assistant = agent(AgentRuntime(store)) {
            id = key.agentId
            sessionScope { key.owner }
            this.model = model
            limits { maxTurns = 3 }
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
                val editor = Editor(server.model(name), key)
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
                assertEquals(ToolStart("c1", "save"), payloads[payloads.indexOfFirst { it is ModelEnd } + 1])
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
                assertEquals(listOf("Koaks"), editor.writes)
            }
        }
    }

    @Test
    fun truncatedBrokenAndDuplicateCallsHaveNoSideEffects() = runBlocking<Unit> {
        for (name in protocols.keys) for (scenario in listOf("length", "broken", "duplicate")) {
            val data = if (scenario == "broken") frames(name, "save").dropLast(1) else frames(name, scenario)
            TestServer { exchange, _ -> exchange.reply(data) }.use { server ->
                val editor = Editor(server.model(name), key)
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
                    it.payload is ToolStart || it.payload is ToolEnd
                })
                assertNull(editor.store.load(key))
                assertTrue(editor.writes.isEmpty())
                assertEquals(1, server.requests.size)
            }
        }
    }

    @Test
    fun malformedInputReturnsOneErrorByCallId() = runBlocking<Unit> {
        for (name in protocols.keys) {
            TestServer { exchange, n ->
                exchange.reply(frames(name, if (n == 0) "invalid" else "answer"))
            }.use { server ->
                val editor = Editor(server.model(name), key)
                assertIs<ExecutionResult.Completed>(editor.assistant.run("save", key.sessionId))
                assertTrue(editor.writes.isEmpty())
                val error = editor.store.load(key)!!.turns.first().output.toolResults.single()
                assertEquals(ToolResultBlock("c1", "invalid_input", isError = true), error)
                assertEquals(2, server.requests.size)
                assertTrue(error.text in server.requests.last().toString())
            }
        }
    }

    @Test
    fun collectorFailureEscapesTheHttpAndAgentLayers() = runBlocking<Unit> {
        for (name in protocols.keys) {
            TestServer { exchange, _ -> exchange.reply(frames(name, "answer")) }.use { server ->
                val editor = Editor(server.model(name), key)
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
