package org.koaks

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.koaks.ai.*
import org.koaks.core.agent
import org.koaks.core.run
import org.koaks.core.stream
import org.koaks.framework.*
import org.koaks.runtime.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ToolLoopTest {
    private val owner = SessionOwner("tenant", "user")
    private val key = SessionKey(owner, "editor", "session")

    @Serializable
    private data class Save(@SerialName("draft_id") val id: String, val publish: Boolean = false)

    @Test
    fun runAndStreamDispatchTheSameScriptExactlyOnceEach() = runBlocking<Unit> {
        val call = calls(ToolCallBlock("call", "save"))
        val llm = Script(listOf(call, answer(), call, answer()))
        var writes = 0
        val assistant = agent {
            model = llm
            tools { tool("save", "save draft") { writes++; "ok" } }
        }
        val direct = assertIs<ExecutionResult.Completed>(assistant.run("go"))
        assertEquals(1, writes)
        val streamed = assertIs<ExecutionResult.Completed>(assistant.stream("go").toList().result())
        assertEquals(2, writes)
        assertEquals(direct.text, streamed.text)
        assertEquals(direct.usage, streamed.usage)
        assertEquals(direct.completedTurns, streamed.completedTurns)
        assertEquals(4, llm.requests.size)
    }

    @Test
    fun competingRuntimesDoNotReplayAWriteOnVersionConflict() = runBlocking<Unit> {
        val store = InMemorySessionStore()
        val running = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var writes = 0
        val delayed = agent(AgentRuntime(store)) {
            model = Script(listOf(calls(ToolCallBlock("write", "save"))))
            id = key.agentId
            sessionScope { owner }
            tools {
                tool("save", "save draft") {
                    writes++
                    running.complete(Unit)
                    release.await()
                    "saved"
                }
            }
        }
        val other = agent(AgentRuntime(store)) {
            model = Script(listOf(answer()))
            id = key.agentId
            sessionScope { owner }
        }
        withTimeout(5_000) {
            val first = async { delayed.run("go", key.sessionId) }
            running.await()
            val winner = assertIs<ExecutionResult.Completed>(other.run("second", key.sessionId))
            release.complete(Unit)
            val conflict = assertIs<ExecutionResult.Failed>(first.await())
            assertEquals("session_conflict", conflict.reason)
            assertEquals(listOf("write"), conflict.executedCallIds)
            assertEquals(0, conflict.completedTurns)
            assertEquals(1, writes)
            assertEquals(winner.executionId, store.load(key)!!.turns.single().executionId)
        }
    }

    @Test
    fun twoToolsOneCommitAndAFinalAnswer() = runBlocking<Unit> {
        val first = ToolCallBlock("a", "list")
        val second = ToolCallBlock("b", "save", """{"draft_id":"secret"}""")
        val llm = Script(listOf(calls(first, second), answer()))
        val store = InMemorySessionStore()
        val trace = mutableListOf<String>()
        val approvals = mutableListOf<ApprovalRequest<SessionOwner>>()
        val contexts = mutableListOf<ExecutionContext>()
        val assistant = agent<SessionOwner>(AgentRuntime(store)) {
            id = key.agentId
            model = llm
            sessionScope { it }
            limits { maxTurns = 2 }
            tools {
                tool("list", "list drafts") {
                    trace += "list"
                    "private output"
                }
                tool<Save>("save", "save draft") { draft ->
                    contexts += context.execution
                    trace += "save ${context.external.userId}/${draft.id}"
                    progress("saving")
                    "saved"
                }
            }
            permissions {
                requireApproval("save")
                handler = { approvals += it; true }
            }
            hooks {
                onExecution {
                    before { trace += "execution" }
                    after { trace += "/execution" }
                }
                onTurn {
                    before { trace += "turn ${it.context.execution.turn}" }
                    after { trace += "/turn ${it.toolResults.size}" }
                }
                onModel {
                    before { trace += "model" }
                    after { trace += "/model" }
                }
                onTool {
                    before {
                        trace += "before ${it.name}"
                        if (it.name == "save") it.requireApproval()
                    }
                    after { trace += "after ${it.status}" }
                }
            }
        }
        val events = assistant.stream("go", owner, key.sessionId).toList()
        val result = assertIs<ExecutionResult.Completed>(events.result())
        assertEquals("final", result.text)
        assertEquals(2, result.completedTurns)
        assertEquals(Usage(7, 10), result.usage)
        assertTrue(result.usageComplete)
        assertEquals(listOf(
            "execution", "turn 1", "model", "/model", "before list", "list", "after Completed",
            "before save", "save user/secret", "after Completed", "/turn 2",
            "turn 2", "model", "/model", "/turn 0", "/execution",
        ), trace)
        assertEquals(second, approvals.single().call)
        assertSame(owner, approvals.single().context.external)
        assertSame(llm.requests.first(), contexts.single().request)
        val tools = llm.requests.first().tools
        assertEquals(listOf("list", "save"), tools.map { it.name })
        val schema = Json.parseToJsonElement(tools.last().parameters).jsonObject
        assertEquals("""["draft_id"]""", schema["required"].toString())
        val turns = store.load(key)!!.turns
        assertEquals(listOf(1, 2), turns.map { it.turn })
        assertEquals(listOf(UserMessage("go"), null), turns.map { it.input })
        assertEquals(listOf(result.executionId), turns.map { it.executionId }.distinct())
        assertEquals(listOf(ToolResultBlock("a", "private output"), ToolResultBlock("b", "saved")),
            turns.first().output.toolResults)
        assertEquals(listOf(UserMessage("go")) + turns.first().output.messages, llm.requests.last().messages)
        assertEquals((1L..events.size.toLong()).toList(), events.map { it.seq })
        assertTrue(events.all { it.source == ExecutionRef(key.agentId, result.executionId, key.sessionId) })
        assertEquals(listOf(
            Execution.Start, Turn.Start, Turn.ModelEnd(FinishReason.ToolCalls),
            Tool.Requested("a", "list"), Tool.Start("a", "list"), Tool.End("a", ToolStatus.Success),
            Tool.Requested("b", "save"), Approval.Requested("b", "save"), Tool.Start("b", "save"),
            Tool.Progress("b", "saving"), Tool.End("b", ToolStatus.Success),
            Turn.End(TurnStatus.Completed, CommitStatus.Committed, Usage(2, 3)),
            Turn.Start, Turn.ModelEnd(FinishReason.Stop),
            Turn.End(TurnStatus.Completed, CommitStatus.Committed, Usage(5, 7)), Execution.End(result),
        ), events.map { it.payload })
        assertFalse(events.toString().contains("secret"))
        assertFalse(events.toString().contains("private output"))
    }

    @Test
    fun validationAndDenialSkipExecutionAndReturnPairedErrors() = runBlocking<Unit> {
        val llm = Script(listOf(calls(
            ToolCallBlock("1", "unknown"),
            ToolCallBlock("2", "save", """{"wrong":true}"""),
            ToolCallBlock("3", "save", """{"draft_id":"1"}"""),
            ToolCallBlock("4", "save", """{"draft_id":"2"}"""),
        ), answer()))
        var executions = 0
        var approvals = 0
        val exits = mutableListOf<HookStatus>()
        val assistant = agent {
            model = llm
            permissions {
                requireApproval("save")
                handler = { approvals++; false }
            }
            tools { tool<Save>("save", "save draft") { _ -> executions++; "ok" } }
            hooks {
                onTool {
                    before { if (it.callId == "3") it.deny("policy") }
                    after { exits += it.status }
                }
            }
        }
        val events = assistant.stream("go").toList()
        assertIs<ExecutionResult.Completed>(events.result())
        assertEquals(0, executions)
        assertEquals(1, approvals)
        assertEquals(listOf(HookStatus.Denied, HookStatus.Denied), exits)
        assertTrue(events.none { it.payload is Tool.Start || it.payload is Tool.End })
        val errors = llm.requests.last().messages.filterIsInstance<ToolResultBlock>()
        assertEquals(listOf("1", "2", "3", "4"), errors.map { it.callId })
        assertTrue(errors.all { it.isError })
        assertEquals(listOf("unknown_tool", "invalid_input", "policy", "approval_denied"), errors.map { it.text })
    }

    @Test
    fun aMissingOrTimedOutApproverFailsClosed() = runBlocking<Unit> {
        for (timeout in listOf(false, true)) {
            val llm = Script(listOf(calls(ToolCallBlock("a", "save")), answer()))
            var executions = 0
            val assistant = agent {
                model = llm
                tools { tool("save", "save") { executions++; "ok" } }
                permissions {
                    requireApproval("save")
                    if (timeout) {
                        timeoutMillis = 50
                        handler = { awaitCancellation() }
                    }
                }
            }
            val events = withTimeout(5_000) { assistant.stream("go").toList() }
            assertIs<ExecutionResult.Completed>(events.result())
            assertEquals(1, events.count { it.payload is Tool.Denied })
            assertEquals(0, executions)
        }
    }

    @Test
    fun cancellationDuringApprovalUnwindsEveryStageAndFreesSession() = runBlocking<Unit> {
        val llm = Script(listOf(calls(ToolCallBlock("a", "save")), answer()))
        val waiting = CompletableDeferred<Unit>()
        val exits = mutableListOf<String>()
        val assistant = agent {
            model = llm
            id = key.agentId
            sessionScope { owner }
            tools { tool("save", "save") { error("never reached") } }
            permissions {
                requireApproval("save")
                handler = { waiting.complete(Unit); awaitCancellation() }
            }
            hooks {
                onExecution { after { exits += "execution ${it.status}" } }
                onTurn { after { exits += "turn ${it.status}" } }
                onTool { after { exits += "tool ${it.status}" } }
            }
        }
        withTimeout(5_000) {
            val first = async { assistant.run("go", key.sessionId) }
            waiting.await()
            first.cancelAndJoin()
        }
        assertEquals(listOf("tool Cancelled", "turn Cancelled", "execution Cancelled"), exits)
        assertIs<ExecutionResult.Completed>(assistant.run("other", key.sessionId))
        assertEquals(listOf(UserMessage("other")), llm.requests.last().messages)
    }

    @Test
    fun aCollectorFailureDuringToolProgressEscapesUnchanged() = runBlocking<Unit> {
        val failure = IllegalStateException("disconnected")
        val assistant = agent {
            model = Script(listOf(calls(ToolCallBlock("c", "read"))))
            tools { tool("read", "read") { progress("started"); "done" } }
        }
        val actual = assertFailsWith<IllegalStateException> {
            assistant.stream("go").collect { if (it.payload is Tool.Progress) throw failure }
        }
        assertSame(failure, actual)
    }
}
