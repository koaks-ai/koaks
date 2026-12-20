package org.koaks.framework

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.koaks.ai.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MultiTurnTest {
    private val agent = AgentInfo("editor")
    private val ref = ExecutionRef(agent.id, "execution")
    private val call = ToolCallBlock("id", "write")
    private val toolResponse = ModelResponse(AssistantMessage(listOf(call)), FinishReason.ToolCalls, Usage(1, 2))
    private val final = ModelResponse(AssistantMessage("done"), FinishReason.Stop, Usage(3, 4))

    private class ModelScript(private vararg val script: List<ModelEvent>) : Model {
        override val ref = ModelRef("test", "model", "script")
        val requests = mutableListOf<ModelRequest>()

        override fun stream(request: ModelRequest): Flow<ModelEvent> = flow {
            requests += request
            for (event in script[requests.lastIndex]) emit(event)
        }
    }

    private class Host {
        val events = mutableListOf<EventPayload>()
        val outputs = mutableListOf<TurnOutput>()
        var loads = 0
        var writes = 0
        var approvals = 0
        val hooks = Hooks<Unit>().apply {
            onTurn {
                before { turn ->
                    turn.bindTool(ToolDefinition<Unit, String>(ToolSchema("write", "save"), { it }) {
                        writes++
                        "saved"
                    })
                }
            }
            onTool { before { it.requireApproval() } }
        }
    }

    private suspend fun Host.execute(
        model: Model,
        commit: suspend (Int, TurnOutput) -> CommitStatus = { _, _ -> CommitStatus.NotRequired },
    ): ExecutionResult {
        val loop = AgentLoop(agent, model, hooks) { approvals++; true }
        return loop.execute(
            ref, "input", Unit,
            history = { loads++; emptyList() },
            commit = { number, output -> outputs += output; commit(number, output) },
            emit = { _, event -> events += event },
        )
    }

    @Test
    fun stopBeforeExecutionDoesNotReadHistory() = runBlocking<Unit> {
        val host = Host()
        var observed: ExecutionResult? = null
        host.hooks.onExecution {
            before { it.stop("blocked") }
            after { observed = it.result }
        }
        val model = ModelScript()
        val result = assertIs<ExecutionResult.Stopped>(host.execute(model))
        assertEquals("blocked", result.reason)
        assertSame(result, observed)
        assertEquals(0, host.loads)
        assertTrue(host.events.isEmpty() && model.requests.isEmpty() && host.outputs.isEmpty())
    }

    @Test
    fun noSideEffectsUntilTheWholeStreamAndEveryIdAreValid() = runBlocking<Unit> {
        val duplicate = toolResponse.copy(message = AssistantMessage(listOf(call, call)))
        val blank = toolResponse.copy(message = AssistantMessage(listOf(call, call.copy(callId = " "))))
        val end = ModelEvent.End(toolResponse)
        val partial = listOf(
            ModelEvent.ToolInputStart(call.callId, call.name),
            ModelEvent.ToolInputDelta(call.callId, "sensitive"),
            ModelEvent.ToolInputEnd(call.callId),
            ModelEvent.ToolCall(call),
        )
        for (tail in listOf(
            emptyList(),
            listOf(end, end),
            listOf(end, ModelEvent.TextDelta("late", "late")),
            listOf(ModelEvent.End(duplicate)),
            listOf(ModelEvent.End(blank)),
            listOf(ModelEvent.End(toolResponse.copy(finish = FinishReason.Stop))),
            listOf(ModelEvent.End(final.copy(finish = FinishReason.ToolCalls))),
            listOf(ModelEvent.End(toolResponse.copy(finish = FinishReason.Error))),
        )) {
            val host = Host()
            assertIs<ExecutionResult.Failed>(host.execute(ModelScript(partial + tail)))
            assertEquals(0, host.approvals)
            assertEquals(0, host.writes)
            assertTrue(host.outputs.isEmpty())
            assertTrue(host.events.none { it is Tool.Requested })
            assertFalse(host.events.toString().contains("sensitive"))
            assertEquals(1, host.events.count { it is Turn.End })
        }
    }

    @Test
    fun truncatedSecondTurnPreservesCommittedHistoryAndBothUsageReports() = runBlocking<Unit> {
        val truncated = toolResponse.copy(finish = FinishReason.Length)
        val model = ModelScript(
            listOf(ModelEvent.End(toolResponse)),
            listOf(ModelEvent.ToolInputEnd(call.callId), ModelEvent.End(truncated)),
        )
        val host = Host()
        val result = assertIs<ExecutionResult.Incomplete>(host.execute(model))
        assertEquals(1, result.completedTurns)
        assertEquals(Usage(2, 4), result.usage)
        assertEquals(1, host.writes)
        assertEquals(1, host.approvals)
        assertEquals(1, host.outputs.size)
        assertEquals(1, host.loads)
        assertEquals(1, host.events.count { it is Tool.Requested })
        assertEquals(Turn.ModelEnd(FinishReason.Length), host.events.filterIsInstance<Turn.ModelEnd>().last())
        assertEquals(Turn.End(TurnStatus.Incomplete, CommitStatus.NotCommitted, Usage(1, 2)), host.events.last())
    }

    @Test
    fun hostedCallsAreNeverDispatchedLocally() = runBlocking<Unit> {
        val remote = call.copy(executor = ToolExecutor.Provider)
        val hosted = AssistantMessage(listOf(remote, ToolResultBlock("id", "remote"), TextBlock("done")))
        val host = Host()
        val result = host.execute(ModelScript(listOf(ModelEvent.End(final.copy(message = hosted)))))
        assertEquals("done", assertIs<ExecutionResult.Completed>(result).text)
        assertEquals(0, host.approvals)
        assertEquals(0, host.writes)
        assertEquals(listOf(hosted), host.outputs.single().messages)
        assertTrue(host.events.none { it is Tool.Requested })
    }

    @Test
    fun stoppedNextCandidateHasNoStaleRequestOrEmptyTurnEvents() = runBlocking<Unit> {
        val host = Host()
        val after = mutableListOf<TurnAfter<Unit>>()
        host.hooks.onTurn {
            before { if (it.context.execution.turn == 2) it.stop("enough") }
            after { after += it }
        }
        val model = ModelScript(listOf(ModelEvent.End(toolResponse)))
        val result = assertIs<ExecutionResult.Stopped>(host.execute(model))
        assertEquals(1, result.completedTurns)
        assertEquals(Usage(1, 2), result.usage)
        assertEquals(listOf(HookStatus.Completed, HookStatus.Skipped), after.map { it.status })
        assertNull(after.last().context.execution.request)
        assertNull(after.last().response)
        assertTrue(after.last().toolResults.isEmpty())
        assertEquals(CommitStatus.NotCommitted, after.last().commitStatus)
        assertEquals(1, host.events.count { it == Turn.Start })
        assertEquals(1, host.events.count { it is Turn.End })
        assertEquals(1, model.requests.size)
    }

    @Test
    fun failedCommitReportsCompletedSideEffectWithoutRetrying() = runBlocking<Unit> {
        for (status in listOf(CommitStatus.Failed, CommitStatus.Unknown)) {
            val host = Host()
            val trace = mutableListOf<Any>()
            host.hooks.onTool { after { trace += it.status } }
            host.hooks.onTurn { after { trace += it.commitStatus } }
            val model = ModelScript(listOf(ModelEvent.End(toolResponse)))
            val result = host.execute(model) { _, _ -> status }
            assertEquals(listOf("id"), assertIs<ExecutionResult.Failed>(result).executedCallIds)
            assertEquals(0, result.completedTurns)
            assertEquals(1, host.writes)
            assertEquals(1, model.requests.size)
            assertEquals(listOf<Any>(HookStatus.Completed, status), trace)
        }
    }
}
