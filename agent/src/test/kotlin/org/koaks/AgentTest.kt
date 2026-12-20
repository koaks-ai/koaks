package org.koaks

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.koaks.ai.AssistantMessage
import org.koaks.ai.FinishReason
import org.koaks.ai.Model
import org.koaks.ai.ModelEvent
import org.koaks.ai.ModelRef
import org.koaks.ai.ModelRequest
import org.koaks.ai.ModelResponse
import org.koaks.ai.Usage
import org.koaks.ai.UserMessage
import org.koaks.core.agent
import org.koaks.core.run
import org.koaks.core.stream
import org.koaks.framework.CommitStatus
import org.koaks.framework.Execution
import org.koaks.framework.ExecutionResult
import org.koaks.framework.Plugin
import org.koaks.framework.Text
import org.koaks.framework.Turn
import org.koaks.framework.TurnStatus
import org.koaks.runtime.AgentRuntime
import org.koaks.runtime.InMemorySessionStore
import org.koaks.runtime.SessionKey
import org.koaks.runtime.SessionOwner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame

class AgentTest {
    private class ScriptedModel : Model {
        override val ref = ModelRef("test", "echo", "local")
        val requests = mutableListOf<ModelRequest>()
        var finish = FinishReason.Stop
        val waiting = CompletableDeferred<Unit>()
        override fun stream(request: ModelRequest): Flow<ModelEvent> = flow {
            requests += request
            val text = (request.messages.last() as UserMessage).text
            if (text == "wait") {
                waiting.complete(Unit)
                awaitCancellation()
            }
            emit(ModelEvent.TextStart("t"))
            emit(ModelEvent.TextDelta("t", text))
            emit(ModelEvent.TextEnd("t", text))
            emit(ModelEvent.End(ModelResponse(AssistantMessage(text), finish, Usage(1, 2))))
        }
    }

    @Test
    fun runAndStreamEachCallTheModelOnce() = runBlocking<Unit> {
        val llm = ScriptedModel()
        val assistant = agent { model = llm }
        val stream = assistant.stream("hello")
        assertEquals(0, llm.requests.size)
        val events = stream.toList()
        val result = assertIs<ExecutionResult.Completed>(assertIs<Execution.End>(events.last().payload).result)
        assertEquals("hello", result.text)
        assertEquals(1, result.completedTurns)
        assertEquals(Usage(1, 2), result.usage)
        assertEquals(listOf(result.executionId), events.map { it.source.executionId }.distinct())
        assertEquals((1L..8L).toList(), events.map { it.seq })
        assertEquals(listOf(null, 1, 1, 1, 1, 1, 1, null), events.map { it.turn })
        assertEquals(
            listOf(
                Execution.Start, Turn.Start, Text.Start("t"), Text.Delta("t", "hello"), Text.End("t", "hello"),
                Turn.ModelEnd(FinishReason.Stop), Turn.End(TurnStatus.Completed, CommitStatus.NotRequired, Usage(1, 2)),
                Execution.End(result),
            ),
            events.map { it.payload },
        )
        assertNotEquals(result.executionId, stream.toList().first().source.executionId)
        val answer = assertIs<ExecutionResult.Completed>(assistant.run("hello"))
        assertEquals(result.text, answer.text)
        assertEquals(listOf(1, 1, 1), llm.requests.map { it.messages.size })
    }

    @Test
    fun executionIdLinksHooksEventsResultsAndCommittedTurns() = runBlocking<Unit> {
        val store = InMemorySessionStore()
        val key = SessionKey(SessionOwner("A", "user"), "editor", "chat")
        val hookIds = mutableListOf<String>()
        val assistant = agent(runtime = AgentRuntime(store)) {
            id = key.agentId
            model = ScriptedModel()
            sessionScope { key.owner }
            hooks {
                onExecution {
                    before { hookIds += it.context.execution.ref.executionId }
                    after { hookIds += it.context.execution.ref.executionId }
                }
            }
        }

        val events = assistant.stream("first", key.sessionId).toList()
        val first = assertIs<Execution.End>(events.last().payload).result.executionId
        val second = assistant.run("second", key.sessionId).executionId

        assertNotEquals(first, second)
        assertEquals(listOf(first), events.map { it.source.executionId }.distinct())
        assertEquals(listOf(first, first, second, second), hookIds)
        assertEquals(listOf(first, second), store.load(key)?.turns?.map { it.executionId })
    }

    @Test
    fun sharedAgentSeparatesSessionsAndSelectsPluginInputPerExecution() = runBlocking<Unit> {
        val llm = ScriptedModel()
        val tenants = mutableListOf<String>()
        val plugin = Plugin<String> { hooks ->
            hooks.onTurn { before { tenants += it.context.external } }
        }
        val assistant = agent<SessionOwner> {
            id = "editor"
            model = llm
            sessionScope { it }
            plugin(plugin) { it.tenantId }
        }
        val alice = SessionOwner("A", "user")
        assistant.run("first", alice, "chat")
        assistant.run("other", SessionOwner("B", "user"), "chat")
        assistant.run("next", alice, "chat")
        assistant.run("unrelated", alice)
        assertEquals(listOf("A", "B", "A", "A"), tenants)
        assertEquals(listOf(1, 1, 3, 1), llm.requests.map { it.messages.size })
        assertEquals(UserMessage("first"), llm.requests[2].messages.first())
    }

    @Test
    fun incompleteTurnDoesNotBecomeHistory() = runBlocking<Unit> {
        val llm = ScriptedModel()
        val assistant = sessionAgent(llm)
        llm.finish = FinishReason.Length
        val result = assertIs<ExecutionResult.Incomplete>(assistant.run("partial", "chat"))
        assertEquals(0, result.completedTurns)
        llm.finish = FinishReason.Stop
        assertIs<ExecutionResult.Completed>(assistant.run("next", "chat"))
        assertEquals(listOf(UserMessage("next")), llm.requests.last().messages)
    }

    @Test
    fun busySessionIsReleasedOnCancellationAndCollectorFailure() = runBlocking<Unit> {
        withTimeout(5_000) {
            val llm = ScriptedModel()
            val assistant = sessionAgent(llm)
            val first = async { assistant.run("wait", "chat") }
            llm.waiting.await()
            val busy = assertIs<ExecutionResult.Failed>(assistant.run("busy", "chat"))
            assertEquals("session_busy", busy.reason)
            assertEquals(1, llm.requests.size)
            first.cancelAndJoin()

            val failure = IllegalStateException("consumer disconnected")
            val thrown = assertFailsWith<IllegalStateException> {
                assistant.stream("lost", "chat").collect { if (it.payload is Text.Delta) throw failure }
            }
            assertSame(failure, thrown)
            assertIs<ExecutionResult.Completed>(assistant.run("ok", "chat"))
            assertEquals(listOf(1, 1, 1), llm.requests.map { it.messages.size })
        }
    }

    @Test
    fun validatesDefinitionsAndClosesOnlyOnce() = runBlocking<Unit> {
        assertFailsWith<IllegalArgumentException> { agent {} }
        assertFailsWith<IllegalArgumentException> { agent { model = ScriptedModel(); model = ScriptedModel() } }
        assertFailsWith<IllegalArgumentException> {
            agent { model = ScriptedModel(); sessionScope { SessionOwner("A", "user") } }
        }
        val trace = mutableListOf<String>()
        val assistant = agent {
            model = ScriptedModel()
            hooks {
                onAgent {
                    created { trace += "created" }
                    closed { trace += "closed" }
                }
            }
        }
        assertFailsWith<IllegalArgumentException> { assistant.run("missing owner", "chat") }
        assistant.close()
        assistant.close()
        assertEquals(listOf("created", "closed"), trace)
        assertFailsWith<IllegalStateException> { assistant.run("closed") }
    }

    private fun sessionAgent(llm: Model) = agent {
        id = "assistant"
        model = llm
        sessionScope { SessionOwner("A", "user") }
    }
}
