package org.koaks.framework

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.koaks.ai.FinishReason
import org.koaks.ai.Message
import org.koaks.ai.Model
import org.koaks.ai.ModelEvent
import org.koaks.ai.ModelResponse
import org.koaks.ai.UnsupportedModelInputException
import org.koaks.ai.UserMessage
import org.koaks.ai.generate
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Drives model calls and hook stages for a reusable agent definition.
 * Construction captures the registrations in [hooks]. Each [execute] call registers callbacks
 * on its own [ExecutionState] and receives its own history, commit, and event callbacks.
 */
class AgentLoop<C : Any>(
    val agent: AgentInfo,
    private val model: Model,
    hooks: Hooks<C> = Hooks(),
    private val approve: (suspend (ApprovalRequest<C>) -> Boolean)? = null,
) : AutoCloseable {
    private val hookRegistrations = hooks.registrations.toList()
    private val onClose = hooks.lifecycle.ends.reversed()
    private val closed = AtomicBoolean()

    init {
        hooks.lifecycle.starts.toList().forEach { it(agent) }
    }

    /** Prevents further executions. The caller remains responsible for the supplied model. */
    override fun close() {
        if (closed.compareAndSet(false, true)) onClose.forEach { it(agent) }
    }

    /**
     * Executes one invocation. The runtime owns session access, [Execution.Start] and [Execution.End].
     *
     * @param history Loads prior messages once, after execution hooks allow the request.
     * @param commit Atomically saves one assistant message and its ordered local tool results.
     * @param emit Delivers a public payload with its turn number. Collector failures propagate.
     */
    suspend fun execute(
        ref: ExecutionRef,
        input: String,
        external: C,
        history: suspend () -> List<Message>,
        commit: suspend (Int, TurnOutput) -> CommitStatus,
        emit: suspend (Int, EventPayload) -> Unit,
    ): ExecutionResult = execute(ref, UserMessage(input), external, history, commit, emit)

    suspend fun execute(
        ref: ExecutionRef,
        input: UserMessage,
        external: C,
        history: suspend () -> List<Message>,
        commit: suspend (Int, TurnOutput) -> CommitStatus,
        emit: suspend (Int, EventPayload) -> Unit,
    ): ExecutionResult {
        check(!closed.get()) { "Agent is closed" }
        require(ref.agentId == agent.id) { "Execution belongs to a different agent" }
        // onExecution.before sees this read-only snapshot before the loop loads session history.
        val context = ExecutionContext(ref, agent, input.text, listOf(input), model.ref, inputMessage = input)
        // The loop keeps one mutable state per execution, replacing its context as the execution progresses.
        val state = ExecutionState(context)

        val send = eventSender(state, emit)
        val dispatcher = ToolDispatcher(state, external, approve, send)

        val result = try {
            hookRegistrations.forEach { register -> register(external, state) }
            state.hooks.execution.around(recover = { error -> state.recoverExecution(error) }) {
                val previous = history()
                state.context = state.context.copy(messages = java.util.List.copyOf(previous + input))
                val outcome = runTurns(state, previous.size, dispatcher, commit, send)
                state.recordResult(outcome)
            }
        } catch (failure: DeliveryFailure) {
            throw failure.original
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            ExecutionResult.Failed(ref.executionId, "execution_failed")
        }

        return result
    }

    private fun ExecutionState.recoverExecution(error: Exception): ExecutionResult {
        val outcome = when (error) {
            is DeliveryFailure -> throw error
            is StopExecution -> ExecutionResult.Stopped(context, error.reason)
            else -> failed("execution_failed")
        }
        return recordResult(outcome)
    }

    // Both paths must expose the same result to onExecution.after before the hooks unwind.
    private fun ExecutionState.recordResult(outcome: ExecutionResult): ExecutionResult {
        result = outcome
        return outcome
    }

    // Preserve the collector's original exception across model and tool error boundaries.
    private fun eventSender(
        state: ExecutionState,
        emit: suspend (Int, EventPayload) -> Unit,
    ): suspend (EventPayload) -> Unit = { payload ->
        try {
            emit(checkNotNull(state.context.turn), payload)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            throw DeliveryFailure(error)
        }
    }

    private suspend fun runTurns(
        state: ExecutionState,
        historySize: Int,
        dispatcher: ToolDispatcher<C>,
        commit: suspend (Int, TurnOutput) -> CommitStatus,
        send: suspend (EventPayload) -> Unit,
    ): ExecutionResult {
        while (true) {
            currentCoroutineContext().ensureActive()
            val number = state.context.completedTurns + 1
            state.currentTurn = TurnState(historySize)
            state.context = state.context.copy(turn = number)
            try {
                val outcome = turn(state, dispatcher, commit, send)
                if (outcome != null) return outcome
            } finally {
                // Later candidates and execution-level hooks must never see a previous request.
                state.context = state.context.copy(turn = null, request = null)
            }
        }
    }

    /** A null outcome continues the loop only after a complete tool turn has committed. */
    private suspend fun turn(
        state: ExecutionState,
        toolDispatcher: ToolDispatcher<C>,
        commit: suspend (Int, TurnOutput) -> CommitStatus,
        send: suspend (EventPayload) -> Unit,
    ): ExecutionResult? {
        val turn = state.currentTurn
        val outcome = try {
            state.hooks.turn.around {
                turn.assemble(state.context.messages)
                val response = callModel(state, send)
                send(Turn.ModelEnd(response.finish))
                when (response.finish) {
                    FinishReason.Length, FinishReason.Filtered, FinishReason.Unknown ->
                        ExecutionResult.Incomplete(
                            state.context, response.message.text, response.finish, state.images + response.message.images,
                        )

                    FinishReason.Error -> state.failed("model_failed")
                    FinishReason.Stop, FinishReason.ToolCalls -> {
                        // Tool fragments cannot trigger execution. Validate all IDs before dispatch.
                        val calls = response.localCalls()
                        for (call in calls) {
                            turn.results += toolDispatcher.dispatch(call)
                        }
                        commitTurn(state, TurnOutput(response.message, turn.results), commit)
                        state.images.addAll(response.message.images)
                        if (calls.isEmpty()) {
                            ExecutionResult.Completed(state.context, response.message.text, state.images)
                        } else null
                    }
                }
            }
        } catch (error: Exception) {
            when (error) {
                is DeliveryFailure, is CancellationException, is StopExecution -> throw error
                is ExecutionFailure -> state.failed(error.reason)
                else -> state.failed("hook_failed")
            }
        }

        if (state.context.request != null) {
            val status = when (outcome) {
                is ExecutionResult.Incomplete -> TurnStatus.Incomplete
                is ExecutionResult.Failed -> TurnStatus.Failed
                else -> TurnStatus.Completed
            }
            send(Turn.End(status, turn.commitStatus, turn.response?.usage))
        }
        return outcome
    }

    private suspend fun callModel(state: ExecutionState, send: suspend (EventPayload) -> Unit): ModelResponse {
        val turn = state.currentTurn
        return state.hooks.model.around {
            // Before hooks may have tightened the output limit or stopped this candidate entirely.
            val request = turn.candidate
            state.context = state.context.copy(request = request)
            send(Turn.Start)
            val response = try {
                model.generate(request) { event ->
                    if (event is ModelEvent.ToolInputError) turn.invalidInputs += event.callId
                    event.toPayload()?.let { send(it) }
                }
            } catch (error: Exception) {
                if (error is CancellationException || error is DeliveryFailure) throw error
                state.context = state.context.copy(usageComplete = false)
                if (error is UnsupportedModelInputException) throw ExecutionFailure("unsupported_input")
                throw ExecutionFailure("model_failed")
            }
            turn.response = response
            val previous = state.context.usage
            val usage = response.usage
            state.context = state.context.copy(
                usage = if (previous != null && usage != null) previous + usage else previous ?: usage,
                usageComplete = state.context.usageComplete && usage != null,
            )
            response
        }
    }

    private suspend fun commitTurn(
        state: ExecutionState,
        output: TurnOutput,
        commit: suspend (Int, TurnOutput) -> CommitStatus,
    ) {
        currentCoroutineContext().ensureActive()
        val number = checkNotNull(state.context.turn)
        val turn = state.currentTurn
        // The store may have applied the write even when its acknowledgement was lost.
        turn.commitStatus = CommitStatus.Unknown
        turn.commitStatus = try {
            commit(number, output)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            throw ExecutionFailure("commit_unknown")
        }
        when (turn.commitStatus) {
            CommitStatus.Unknown -> throw ExecutionFailure("commit_unknown")
            CommitStatus.Conflict -> throw ExecutionFailure("session_conflict")
            CommitStatus.Failed, CommitStatus.NotCommitted -> throw ExecutionFailure("commit_failed")
            CommitStatus.Committed, CommitStatus.NotRequired -> state.context = state.context.copy(
                messages = java.util.List.copyOf(state.context.messages + output.messages),
                completedTurns = number,
            )
        }
    }

    private fun ExecutionState.failed(reason: String): ExecutionResult.Failed {
        val attempt = context.turn?.let { currentTurn }
        return ExecutionResult.Failed(
            context.ref.executionId, reason, context.usage, context.completedTurns, context.usageComplete,
            java.util.List.copyOf(attempt?.executed.orEmpty()), attempt?.unknownCallId,
        )
    }
}
