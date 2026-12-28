package org.koaks.framework

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.koaks.ai.FinishReason
import org.koaks.ai.ModelResponse
import org.koaks.ai.ToolCallBlock
import org.koaks.ai.ToolExecutor
import org.koaks.ai.ToolResultBlock
import java.util.UUID

/** A public failure code. Never forward raw adapter, tool or approval exceptions to a collector. */
internal class ExecutionFailure(val reason: String) : RuntimeException(null, null, false, false)

/** Validate the entire batch before the first tool can have side effects. */
internal fun ModelResponse.localCalls(): List<ToolCallBlock> {
    val calls = message.blocks.filterIsInstance<ToolCallBlock>()
    val ids = mutableSetOf<String>()
    if (calls.any { it.callId.isBlank() || !ids.add(it.callId) }) {
        throw ExecutionFailure("invalid_call_id")
    }

    val local = calls.filter { it.executor == ToolExecutor.Local }
    if ((finish == FinishReason.ToolCalls) != local.isNotEmpty()) {
        throw ExecutionFailure("invalid_finish")
    }
    val hosted = calls.filter { it.executor == ToolExecutor.Provider }.mapTo(mutableSetOf()) { it.callId }
    for (result in message.blocks.filterIsInstance<ToolResultBlock>()) {
        if (!hosted.remove(result.callId)) {
            throw ExecutionFailure("invalid_tool_result")
        }
    }
    return local
}

/** Dispatches one local call at a time using only the tools frozen for the current turn. */
internal class ToolDispatcher<C : Any>(
    private val state: ExecutionState,
    private val external: C,
    private val approve: (suspend (ApprovalRequest<C>) -> Boolean?)?,
) {
    suspend fun dispatch(call: ToolCallBlock): ToolResultBlock {
        currentCoroutineContext().ensureActive()
        try {
            return dispatchLocal(call)
        } catch (error: Exception) {
            if (error is CancellationException || error is DeliveryFailure) throw error
            // A decoder, policy or approval handler can fail before the executor is entered.
            if (call.callId !in state.currentTurn.executed) {
                val reason = (error as? ExecutionFailure)?.reason ?: "hook_failed"
                state.emitter.send(ToolEnd(ToolStatus.Skipped, call.callId, call.name, reason))
            }
            throw error
        }
    }

    private suspend fun dispatchLocal(call: ToolCallBlock): ToolResultBlock {
        val turn = state.currentTurn
        val tool = turn.tool(call.name) ?: return invalid(call, "unknown_tool")
        val input = call.input ?: return invalid(call, "invalid_input")
        val prepared = try {
            tool.prepare(input)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: IllegalArgumentException) {
            return invalid(call, "invalid_input")
        }

        val attempt = ToolAttempt(call)
        turn.tool = attempt
        return try {
            state.hooks.tool.around {
                if (attempt.requiresApproval) {
                    confirm(attempt)
                }
                execute(call, prepared).also { attempt.result = it }
            }
        } catch (denied: ToolDenied) {
            state.emitter.send(ToolEnd(ToolStatus.Skipped, call.callId, call.name, denied.reason))
            checkNotNull(attempt.result)
        } finally {
            turn.tool = null
        }
    }

    private suspend fun invalid(call: ToolCallBlock, reason: String): ToolResultBlock {
        state.emitter.send(ToolEnd(ToolStatus.Skipped, call.callId, call.name, reason))
        return ToolResultBlock(call.callId, reason, isError = true)
    }

    private suspend fun confirm(attempt: ToolAttempt) {
        val call = attempt.call
        val handler = approve ?: attempt.deny("approval_unavailable")
        val id = UUID.randomUUID().toString()
        state.emitter.send(InteractionRequested(id, call.callId, call.name))
        val accepted = try {
            handler(ApprovalRequest(AgentContext(state.context, external), call))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            state.emitter.send(InteractionResolved(id, call.callId, InteractionStatus.Failed))
            throw ExecutionFailure("approval_failed")
        }
        val status = if (accepted == null) InteractionStatus.TimedOut else InteractionStatus.Answered
        state.emitter.send(InteractionResolved(id, call.callId, status))
        if (accepted == null) attempt.deny("approval_timeout")
        if (!accepted) attempt.deny("approval_denied")
    }

    private suspend fun execute(call: ToolCallBlock, prepared: PreparedTool): ToolResultBlock {
        currentCoroutineContext().ensureActive()
        state.emitter.send(ToolStart(call.callId, call.name))
        currentCoroutineContext().ensureActive()
        state.currentTurn.executed += call.callId
        val result = try {
            val text = prepared.invoke(state.context, call.callId, state.events)
            ToolResultBlock(call.callId, text)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: DeliveryFailure) {
            throw failure
        } catch (failure: ToolFailure) {
            ToolResultBlock(call.callId, failure.detail, isError = true)
        } catch (_: Exception) {
            // The tool might have applied an external write. Never retry or ask the model to repeat it.
            state.currentTurn.unknownCallId = call.callId
            state.emitter.send(ToolEnd(ToolStatus.Unknown, call.callId, call.name))
            throw ExecutionFailure("tool_outcome_unknown")
        }
        val status = if (result.isError) ToolStatus.Failed else ToolStatus.Success
        state.emitter.send(ToolEnd(status, call.callId, call.name))
        return result
    }
}
