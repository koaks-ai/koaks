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
        override val info = ModelInfo(ModelRef("test", "model", "script"))
        val requests = mutableListOf<ModelRequest>()

        override fun stream(request: ModelRequest): Flow<ModelEvent> = flow {
            requests += request
            for (event in script[requests.lastIndex]) emit(event)
        }
    }

    private fun toolsThenAnswer(vararg content: ModelEvent.Content) =
        eventModel(ModelRef("test", "model", "script")) { request ->
            if (request.messages.last() is UserMessage) {
                for (event in content) emit(event)
                ModelFinish(FinishReason.ToolCalls, toolResponse.usage)
            } else {
                emit(ModelEvent.TextStart("t"))
                emit(ModelEvent.TextEnd("t", "done"))
                ModelFinish(FinishReason.Stop, final.usage)
            }
        }

    private class Host {
        val events = mutableListOf<EventPayload>()
        val outputs = mutableListOf<TurnOutput>()
        var loads = 0
        var writes = 0
        var toolEntries = 0
        val hooks = Hooks<Unit>().apply {
            onTurn {
                before { turn ->
                    turn.bindTool(ToolDefinition<Unit, String>(ToolSchema("write", "save"), { it }) {
                        writes++
                        "saved"
                    })
                }
            }
            onTool { before { toolEntries++ } }
        }
    }

    private suspend fun Host.execute(
        model: Model,
        commit: suspend (Int, TurnOutput) -> CommitStatus = { _, _ -> CommitStatus.NotRequired },
    ): ExecutionResult {
        val loop = AgentLoop(agent, model, hooks)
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
    fun advertisingAToolInTheRequestDoesNotBindAnExecutor() = runBlocking<Unit> {
        val host = Host()
        val advertised = ToolSchema("unbound", "extra")
        host.hooks.onModel {
            before { it.request = it.request.copy(tools = it.request.tools + advertised) }
        }
        val unbound = call.copy(name = advertised.name)
        val model = ModelScript(
            listOf(ModelEvent.End(toolResponse.copy(message = AssistantMessage(listOf(unbound))))),
            listOf(ModelEvent.End(final)),
        )

        assertIs<ExecutionResult.Completed>(host.execute(model))
        assertEquals(advertised, model.requests.first().tools.last())
        assertEquals(
            ToolResultBlock(unbound.callId, "unknown_tool", isError = true),
            host.outputs.first().toolResults.single(),
        )
        assertEquals(0, host.toolEntries)
        assertEquals(0, host.writes)
    }

    @Test
    fun onlyTheFinalReplacementIsCheckedAgainstDeclaredCapabilities() = runBlocking<Unit> {
        val model = eventModel(ModelRef("test", "model", "script"), {
            capabilities = ModelCapabilities(setOf(Modality.Text), setOf(Modality.Text), setOf(ReasoningEffort.Low))
            reasoningEffort = ReasoningEffort.Low
        }) { request ->
            assertEquals(ReasoningEffort.Low, request.reasoningEffort)
            ModelFinish(FinishReason.Stop)
        }
        val host = Host()
        val snapshots = mutableListOf<ExecutionContext>()
        host.hooks.onModel {
            before { it.request = it.request.copy(reasoningEffort = ReasoningEffort.High) }
            after { snapshots += it.context.execution }
        }
        assertEquals("unsupported_input", assertIs<ExecutionResult.Failed>(host.execute(model)).reason)
        assertNull(snapshots.single().request)
        assertTrue(host.events.isEmpty() && host.outputs.isEmpty())

        host.hooks.onModel {
            before {
                assertEquals(ReasoningEffort.High, it.request.reasoningEffort)
                it.request = it.request.copy(reasoningEffort = null)
            }
        }
        assertIs<ExecutionResult.Completed>(host.execute(model))
        assertEquals(ReasoningEffort.Low, snapshots.last().request?.reasoningEffort)
    }

    @Test
    fun noSideEffectsUntilTheWholeStreamAndEveryIdAreValid() = runBlocking<Unit> {
        val duplicate = toolResponse.copy(message = AssistantMessage(listOf(call, call)))
        val blank = toolResponse.copy(message = AssistantMessage(listOf(call, call.copy(callId = " "))))
        val end = ModelEvent.End(toolResponse)
        val partial = listOf(
            ModelEvent.ToolCallStart(call.callId, call.name),
            ModelEvent.ToolCallDelta(call.callId, "sensitive", call.executor),
            ModelEvent.ToolCallEnd(call),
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
            assertEquals(0, host.toolEntries)
            assertEquals(0, host.writes)
            assertTrue(host.outputs.isEmpty())
            assertTrue(host.events.none { it is ToolStart || it is ToolEnd })
            assertEquals("sensitive", host.events.filterIsInstance<ToolInputDelta>().single().delta)
            assertFalse(host.events.toString().contains("sensitive"))
            assertEquals(1, host.events.count { it is TurnEnd })
        }
    }

    @Test
    fun interleavedInputsHideHostedFragmentsAndDoNotChangeDispatchOrder() = runBlocking<Unit> {
        val a = ToolCallBlock("a", "write", """{"n":1}""")
        val b = ToolCallBlock("b", "write", "{}")
        val remote = ToolCallBlock("remote", "write", "{}", ToolExecutor.Provider)
        val reply = ToolResultBlock(remote.callId, "private output")
        val script = toolsThenAnswer(
            ModelEvent.ToolCallStart("a", "write"),
            ModelEvent.ToolCallDelta("a", """{"n":""", a.executor),
            ModelEvent.ToolCallStart("remote", "write", ToolExecutor.Provider),
            ModelEvent.ToolCallStart("b", "write"),
            ModelEvent.ToolCallDelta("remote", "private input", remote.executor),
            ModelEvent.ToolCallDelta("b", "{}", b.executor),
            ModelEvent.ToolCallEnd(b),
            ModelEvent.ToolCallEnd(remote),
            ModelEvent.ToolResult(reply),
            ModelEvent.ToolCallDelta("a", "1}", a.executor),
            ModelEvent.ToolCallEnd(a),
        )
        val host = Host()
        assertIs<ExecutionResult.Completed>(host.execute(script))
        assertEquals(listOf(
            TurnStart, ModelStart("test", "model"),
            ToolInputStart("a", "write"), ToolInputDelta("a", """{"n":"""),
            ToolInputStart("b", "write"), ToolInputDelta("b", "{}"), ToolInputEnd("b"),
            ToolInputDelta("a", "1}"), ToolInputEnd("a"),
            ModelEnd(ModelStatus.Completed, FinishReason.ToolCalls, Usage(1, 2)),
        ), host.events.takeWhile { it !is ToolStart })
        assertEquals(listOf("a", "b"), host.events.filterIsInstance<ToolStart>().map { it.callId })
        assertEquals(listOf("a", "b"), host.outputs.first().toolResults.map { it.callId })
    }

    @Test
    fun completeCallsWithoutFragmentsGetExactlyOneInputBoundaryPair() = runBlocking<Unit> {
        val host = Host()
        val model = toolsThenAnswer(ModelEvent.ToolCallEnd(call))
        assertIs<ExecutionResult.Completed>(host.execute(model))
        assertEquals(listOf(
            TurnStart, ModelStart("test", "model"), ToolInputStart("id", "write"), ToolInputEnd("id"),
            ModelEnd(ModelStatus.Completed, FinishReason.ToolCalls, Usage(1, 2)),
        ), host.events.takeWhile { it !is ToolStart })
        assertEquals(1, host.writes)
    }

    @Test
    fun invalidInputInTheFoldedMessageSkipsToolHooksAndExecution() = runBlocking<Unit> {
        val model = toolsThenAnswer(
            ModelEvent.ToolCallStart(call.callId, call.name),
            ModelEvent.ToolCallDelta(call.callId, "{", call.executor),
            ModelEvent.ToolCallEnd(call.copy(input = null)),
        )
        val host = Host()
        assertIs<ExecutionResult.Completed>(host.execute(model))
        assertEquals(0, host.toolEntries)
        assertEquals(0, host.writes)
        assertEquals(1, host.events.count { it is ToolInputEnd })
        assertEquals(
            ToolEnd(ToolStatus.Skipped, call.callId, call.name, "invalid_input"),
            host.events.filterIsInstance<ToolEnd>().single(),
        )
        assertEquals(ToolResultBlock(call.callId, "invalid_input", isError = true),
            host.outputs.first().toolResults.single())
    }

    @Test
    fun modelAfterAndModelEndAgreeForEveryFinishReason() = runBlocking<Unit> {
        val cases = listOf(
            Triple(FinishReason.Stop, HookStatus.Completed, ModelStatus.Completed),
            Triple(FinishReason.ToolCalls, HookStatus.Completed, ModelStatus.Completed),
            Triple(FinishReason.Length, HookStatus.Incomplete, ModelStatus.Incomplete),
            Triple(FinishReason.Filtered, HookStatus.Incomplete, ModelStatus.Incomplete),
            Triple(FinishReason.Unknown, HookStatus.Incomplete, ModelStatus.Incomplete),
            Triple(FinishReason.Error, HookStatus.Failed, ModelStatus.Failed),
        )
        for ((finish, hookStatus, modelStatus) in cases) {
            val host = Host()
            val observed = mutableListOf<ModelAfter<Unit>>()
            host.hooks.onModel { after { observed += it } }
            val response = if (finish == FinishReason.ToolCalls) toolResponse else final.copy(finish = finish)
            val model = ModelScript(listOf(ModelEvent.End(response)), listOf(ModelEvent.End(final)))

            host.execute(model)

            assertSame(response, observed.first().response)
            assertEquals(hookStatus, observed.first().status, finish.name)
            assertEquals(ModelEnd(modelStatus, finish, response.usage), host.events.filterIsInstance<ModelEnd>().first())
        }
    }

    @Test
    fun truncatedSecondTurnPreservesCommittedHistoryAndBothUsageReports() = runBlocking<Unit> {
        val model = eventModel(ModelRef("test", "model", "script")) { request ->
            emit(ModelEvent.ToolCallEnd(call))
            val finish = if (request.messages.last() is UserMessage) FinishReason.ToolCalls else FinishReason.Length
            ModelFinish(finish, toolResponse.usage)
        }
        val host = Host()
        val result = assertIs<ExecutionResult.Incomplete>(host.execute(model))
        assertEquals(1, result.completedTurns)
        assertEquals(Usage(2, 4), result.usage)
        assertEquals(1, host.writes)
        assertEquals(1, host.toolEntries)
        assertEquals(1, host.outputs.size)
        assertEquals(1, host.loads)
        assertEquals(2, host.events.count { it is ToolInputEnd })
        assertEquals(1, host.events.count { it is ToolStart })
        assertEquals(1, host.events.count { it is ToolEnd })
        assertEquals(ModelEnd(ModelStatus.Incomplete, FinishReason.Length, Usage(1, 2)),
            host.events.filterIsInstance<ModelEnd>().last())
        assertEquals(TurnEnd(TurnStatus.Incomplete, CommitStatus.NotCommitted, Usage(1, 2)), host.events.last())
    }

    @Test
    fun completeHostedCallsStayOutOfTheLocalToolStream() = runBlocking<Unit> {
        val remote = call.copy(executor = ToolExecutor.Provider)
        val reply = ToolResultBlock(remote.callId, "remote")
        val model = eventModel(ModelRef("test", "model", "script")) {
            emit(ModelEvent.ToolCallEnd(remote))
            emit(ModelEvent.ToolResult(reply))
            emit(ModelEvent.TextStart("t"))
            emit(ModelEvent.TextEnd("t", "done"))
            ModelFinish(FinishReason.Stop)
        }
        val host = Host()
        val result = host.execute(model)
        assertEquals("done", assertIs<ExecutionResult.Completed>(result).text)
        assertEquals(0, host.toolEntries)
        assertEquals(0, host.writes)
        val message = assertIs<AssistantMessage>(host.outputs.single().messages.single())
        assertEquals(listOf(remote, reply, TextBlock("done")), message.blocks)
        assertTrue(host.events.none {
            it is ToolInputStart || it is ToolInputEnd || it is ToolStart || it is ToolEnd
        })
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
        assertEquals(1, host.events.count { it == TurnStart })
        assertEquals(1, host.events.count { it is TurnEnd })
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
