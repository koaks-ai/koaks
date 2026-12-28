package org.koaks.framework

import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.koaks.ai.AssistantMessage
import org.koaks.ai.FinishReason
import org.koaks.ai.Model
import org.koaks.ai.ModelEvent
import org.koaks.ai.ModelRef
import org.koaks.ai.ModelRequest
import org.koaks.ai.ModelResponse
import org.koaks.ai.UserMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame

class AgentLoopTest {
    private val agent = AgentInfo("test")
    private val model = object : Model {
        override val ref = ModelRef("test", "scripted", "local")
        override fun stream(request: ModelRequest) = flow {
            emit(ModelEvent.End(ModelResponse(AssistantMessage("answer"), FinishReason.Stop)))
        }
    }

    @Test
    fun callbacksSurroundTheModelAndCommitInOrder() = runBlocking<Unit> {
        val trace = mutableListOf<String>()
        val snapshots = mutableListOf<ExecutionContext>()
        var observed: ExecutionResult? = null
        val hooks = Hooks<Unit>().apply {
            onExecution {
                before { trace += "execution"; snapshots += it.context.execution }
                after {
                    trace += "/execution"
                    snapshots += it.context.execution
                    observed = it.result
                }
            }
            onTurn {
                before { trace += "turn"; snapshots += it.context.execution }
                after { trace += "/turn"; snapshots += it.context.execution }
            }
            onModel {
                before { trace += "model"; snapshots += it.context.execution }
                after { trace += "/model"; snapshots += it.context.execution }
            }
        }
        val loop = AgentLoop(agent, model, hooks)
        val result = loop.execute(
            ExecutionRef(agent.id, "execution", "session"), "input", Unit,
            history = { trace += "history"; listOf(UserMessage("history")) },
            commit = { _, _ -> trace += "commit"; CommitStatus.Committed },
            emit = { _, _ -> },
        )
        assertIs<ExecutionResult.Completed>(result)
        assertSame(result, observed)
        assertEquals(
            listOf("execution", "history", "turn", "model", "/model", "commit", "/turn", "/execution"),
            trace,
        )
        assertEquals(listOf(1, 2, 2, 2, 3, 3), snapshots.map { it.messages.size })
        assertEquals(listOf(null, 1, 1, 1, 1, null), snapshots.map { it.turn })
        assertEquals(listOf(false, false, false, true, true, false), snapshots.map { it.request != null })
        assertEquals(listOf(0, 0, 0, 0, 1, 1), snapshots.map { it.completedTurns })
    }

    @Test
    fun historyFailureIsVisibleToAfterHookBeforeExecuteReturns() = runBlocking<Unit> {
        var observed: ExecutionAfter<Unit>? = null
        val hooks = Hooks<Unit>().apply {
            onExecution { after { observed = it } }
        }
        val result = AgentLoop(agent, model, hooks).execute(
            ExecutionRef(agent.id, "execution", "session"), "input", Unit,
            history = { error("history unavailable") },
            commit = { _, _ -> error("unexpected commit") },
            emit = { _, _ -> error("unexpected event") },
        )

        assertEquals("execution_failed", assertIs<ExecutionResult.Failed>(result).reason)
        assertEquals(HookStatus.Failed, observed?.status)
        assertSame(result, observed?.result)
    }

    @Test
    fun stoppedCandidateUnwindsOnlyEnteredHooksAndEmitsNoTurn() = runBlocking<Unit> {
        val trace = mutableListOf<String>()
        val hooks = Hooks<Unit>().apply {
            onTurn {
                before { trace += "A" }
                after { trace += "/A" }
            }
            onTurn {
                before { trace += "B"; it.stop("paused") }
                after { trace += "/B ${it.status}" }
            }
            onTurn { after { trace += "/C" } }
        }
        val result = AgentLoop(agent, model, hooks).execute(
            ExecutionRef(agent.id, "execution"), "input", Unit,
            history = { emptyList() },
            commit = { _, _ -> error("unexpected commit") },
            emit = { _, _ -> error("unexpected event") },
        )
        assertEquals(listOf("A", "B", "/B Skipped", "/A"), trace)
        assertEquals("paused", assertIs<ExecutionResult.Stopped>(result).reason)
        assertNull(result.usage)
        assertEquals(0, result.completedTurns)
    }

    @Test
    fun brokenStreamFailsTheTurnWithoutCommit() = runBlocking<Unit> {
        val broken = object : Model {
            override val ref = model.ref
            override fun stream(request: ModelRequest) = flow {
                emit(ModelEvent.ReasoningStart("r"))
                emit(ModelEvent.ReasoningDelta("r", "summary"))
                emit(ModelEvent.ReasoningEnd("r", "summary"))
                emit(ModelEvent.TextStart("text"))
            }
        }
        val events = mutableListOf<EventPayload>()
        var commits = 0
        val result = AgentLoop<Unit>(agent, broken).execute(
            ExecutionRef(agent.id, "execution"), "input", Unit,
            history = { emptyList() },
            commit = { _, _ -> commits++; CommitStatus.NotRequired },
            emit = { _, payload -> events += payload },
        )
        assertIs<ExecutionResult.Failed>(result)
        assertEquals(0, commits)
        assertEquals(
            listOf(
                TurnStart,
                ModelStart("test", "scripted"),
                ReasoningStart("r"),
                ReasoningDelta("r", "summary"),
                ReasoningEnd("r", "summary"),
                TextStart("text"),
                ModelEnd(ModelStatus.Failed),
                TurnEnd(TurnStatus.Failed, CommitStatus.NotCommitted, null),
            ),
            events,
        )
    }

    @Test
    fun lostCommitAcknowledgementDoesNotReportSuccess() = runBlocking<Unit> {
        val events = mutableListOf<EventPayload>()
        val result = AgentLoop<Unit>(agent, model).execute(
            ExecutionRef(agent.id, "execution", "session"), "input", Unit,
            history = { emptyList() },
            commit = { _, _ -> error("connection lost") },
            emit = { _, payload -> events += payload },
        )
        assertEquals("commit_unknown", assertIs<ExecutionResult.Failed>(result).reason)
        assertEquals(0, result.completedTurns)
        assertEquals(TurnEnd(TurnStatus.Failed, CommitStatus.Unknown, null), events.last())
    }
}
