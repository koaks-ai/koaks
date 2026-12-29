package org.koaks.framework

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.koaks.ai.Message
import org.koaks.ai.Model
import org.koaks.ai.ModelRequest
import org.koaks.ai.ModelResponse
import org.koaks.ai.UnsupportedModelInputException
import org.koaks.ai.UserMessage
import java.util.List.copyOf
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
) : AutoCloseable {
    private val hookRegistrations = hooks.registrations.toList()
    private val onClose = mutableListOf<(AgentInfo) -> Unit>()
    private val closed = AtomicBoolean()

    init {
        try {
            for (block in hooks.lifecycle.toList()) {
                block.starts.forEach { it(agent) }
                onClose += block.ends
            }
        } catch (failure: Throwable) {
            closeHooks(failure)
            throw failure
        }
    }

    /** Prevents further executions. The caller remains responsible for the supplied model. */
    override fun close() {
        if (closed.compareAndSet(false, true)) {
            closeHooks()?.let { throw it }
        }
    }

    /** Preserve a startup failure or the first close failure while running every remaining callback. */
    private fun closeHooks(cause: Throwable? = null): Throwable? {
        var failure = cause
        for (close in onClose.asReversed()) {
            try {
                close(agent)
            } catch (error: Throwable) {
                if (failure == null) failure = error
                else if (failure !== error) failure.addSuppressed(error)
            }
        }
        onClose.clear()
        return failure
    }

    /**
     * Executes one invocation. The runtime owns session access, [ExecutionStart] and [ExecutionEnd].
     *
     * @param history Loads prior messages once, after execution hooks allow the request.
     * @param commit Atomically saves one assistant message and its ordered local tool results.
     * @param emit Delivers a payload with its turn number, or null for execution-level events.
     */
    suspend fun execute(
        ref: ExecutionRef,
        input: String,
        external: C,
        history: suspend () -> List<Message>,
        commit: suspend (Int, TurnOutput) -> CommitStatus,
        emit: suspend (Int?, EventPayload) -> Unit,
    ): ExecutionResult = execute(ref, UserMessage(input), external, history, commit, emit)

    suspend fun execute(
        ref: ExecutionRef,
        input: UserMessage,
        external: C,
        history: suspend () -> List<Message>,
        commit: suspend (Int, TurnOutput) -> CommitStatus,
        emit: suspend (Int?, EventPayload) -> Unit,
    ): ExecutionResult {
        check(!closed.get()) { "Agent is closed" }
        require(ref.agentId == agent.id) { "Execution belongs to a different agent" }
        // onExecution.before sees this read-only snapshot before the loop loads session history.
        val context = ExecutionContext(ref, agent, input, listOf(input), model.info)
        // The loop keeps one mutable state per execution, replacing its context as the execution progresses.
        val state = ExecutionState(context, emit)
        val dispatcher = ToolDispatcher(state)

        val result = try {
            hookRegistrations.forEach { register -> register(external, state) }
            state.hooks.execution.around(
                statusOf = ::executionStatus,
                recover = { error -> state.recoverExecution(error) },
            ) {
                val previous = history()
                state.context = state.context.copy(messages = copyOf(previous + input))
                val outcome = runTurns(state, previous.size, dispatcher, commit)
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

    private suspend fun runTurns(
        state: ExecutionState,
        historySize: Int,
        dispatcher: ToolDispatcher,
        commit: suspend (Int, TurnOutput) -> CommitStatus,
    ): ExecutionResult {
        while (true) {
            currentCoroutineContext().ensureActive()
            val number = state.context.completedTurns + 1
            state.currentTurn = TurnState(historySize)
            state.context = state.context.copy(turn = number)
            try {
                val outcome = turn(state, dispatcher, commit)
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
        toolDispatcher: ToolDispatcher,
        commit: suspend (Int, TurnOutput) -> CommitStatus,
    ): ExecutionResult? {
        val turn = state.currentTurn
        val outcome = try {
            state.hooks.turn.around(statusOf = ::executionStatus) {
                val response = callModel(state)
                when (response.status) {
                    ModelStatus.Incomplete ->
                        ExecutionResult.Incomplete(
                            state.context, response.message.text, response.finish, state.images + response.message.images,
                        )

                    ModelStatus.Failed -> state.failed("model_failed")
                    ModelStatus.Completed -> {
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
            state.emitter.send(TurnEnd(status, turn.commitStatus, turn.response?.usage))
        }
        return outcome
    }

    private suspend fun callModel(state: ExecutionState): ModelResponse {
        val turn = state.currentTurn
        val assembled = turn.assemble(state.context.messages)
        turn.candidate = model.prepare(assembled)
        val response = try {
            state.hooks.model.around(statusOf = ::modelHookStatus) {
                val request = freezeRequest(turn.candidate)
                state.context = state.context.copy(request = request)
                state.emitter.send(TurnStart)
                state.emitter.sendAll(turn.contextEvents(assembled, request))
                val ref = state.context.model.ref
                state.emitter.send(ModelStart(ref.provider, ref.id))
                generate(state, request)
            }
        } catch (failure: ExecutionFailure) {
            if (state.context.request != null) state.emitter.send(ModelEnd(ModelStatus.Failed))
            throw failure
        }
        state.emitter.send(response.endEvent())
        return response
    }

    /** Publish one read-only snapshot to the execution context and the model. */
    private fun freezeRequest(candidate: ModelRequest): ModelRequest {
        try {
            val request = model.prepare(candidate)
            model.info.capabilities.checkInput(request)
            return request.copy(messages = copyOf(request.messages), tools = copyOf(request.tools))
        } catch (_: UnsupportedModelInputException) {
            throw ExecutionFailure("unsupported_input")
        }
    }

    private suspend fun generate(state: ExecutionState, request: ModelRequest): ModelResponse {
        val turn = state.currentTurn
        val response = try {
            model.generate(request) { event ->
                event.toAgentPayload()?.let { state.emitter.send(it) }
            }
        } catch (error: Exception) {
            if (error is CancellationException || error is DeliveryFailure) throw error
            state.context = state.context.copy(usageComplete = false)
            if (error is UnsupportedModelInputException) {
                throw ExecutionFailure("unsupported_input")
            }
            throw ExecutionFailure("model_failed")
        }
        turn.response = response
        val previous = state.context.usage
        val usage = response.usage
        state.context = state.context.copy(
            usage = if (previous != null && usage != null) previous + usage else previous ?: usage,
            usageComplete = state.context.usageComplete && usage != null,
        )
        return response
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

/** A null turn result means that the tool turn committed and the loop will continue. */
private fun executionStatus(result: ExecutionResult?): HookStatus = when (result) {
    null, is ExecutionResult.Completed -> HookStatus.Completed
    is ExecutionResult.Incomplete -> HookStatus.Incomplete
    is ExecutionResult.Failed -> HookStatus.Failed
    is ExecutionResult.Stopped -> HookStatus.Skipped
}

private fun modelHookStatus(response: ModelResponse): HookStatus = when (response.status) {
    ModelStatus.Completed -> HookStatus.Completed
    ModelStatus.Incomplete -> HookStatus.Incomplete
    ModelStatus.Failed -> HookStatus.Failed
}
