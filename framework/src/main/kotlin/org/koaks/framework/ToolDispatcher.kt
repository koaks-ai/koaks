package org.koaks.framework

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.koaks.ai.FinishReason
import org.koaks.ai.ModelResponse
import org.koaks.ai.ToolCallBlock
import org.koaks.ai.ToolExecutor
import org.koaks.ai.ToolResultBlock

/** A public failure code. Never forward raw adapter, tool or approval exceptions to a collector. */
internal class ExecutionFailure(val reason: String) : RuntimeException(null, null, false, false)
internal class DeliveryFailure(val original: Exception) : RuntimeException(original)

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
    private val approve: (suspend (ApprovalRequest<C>) -> Boolean)?,
    private val send: suspend (EventPayload) -> Unit,
) {
    suspend fun dispatch(call: ToolCallBlock): ToolResultBlock {
        currentCoroutineContext().ensureActive()
        val turn = state.currentTurn
        send(Tool.Requested(call.callId, call.name))
        val tool = turn.tool(call.name) ?: return invalid(call, "unknown_tool")
        val input = call.input
        if (input == null || call.callId in turn.invalidInputs) return invalid(call, "invalid_input")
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
                if (attempt.requiresApproval) confirm(attempt)
                execute(call, prepared).also { attempt.result = it }
            }
        } catch (denied: ToolDenied) {
            send(Tool.Denied(call.callId, denied.reason))
            checkNotNull(attempt.result)
        } finally {
            turn.tool = null
        }
    }

    private suspend fun invalid(call: ToolCallBlock, reason: String): ToolResultBlock {
        send(Tool.Invalid(call.callId, reason))
        return ToolResultBlock(call.callId, reason, isError = true)
    }

    private suspend fun confirm(attempt: ToolAttempt) {
        val call = attempt.call
        val handler = approve ?: attempt.deny("approval_unavailable")
        send(Approval.Requested(call.callId, call.name))
        val accepted = try {
            handler(ApprovalRequest(AgentContext(state.context, external), call))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            throw ExecutionFailure("approval_failed")
        }
        if (!accepted) {
            attempt.deny("approval_denied")
        }
    }

    private suspend fun execute(call: ToolCallBlock, prepared: PreparedTool): ToolResultBlock {
        currentCoroutineContext().ensureActive()
        send(Tool.Start(call.callId, call.name))
        currentCoroutineContext().ensureActive()
        state.currentTurn.executed += call.callId
        val result = try {
            val text = prepared.invoke(state.context, call.callId) {
                send(Tool.Progress(call.callId, it))
            }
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
            send(Tool.End(call.callId, ToolStatus.Unknown))
            throw ExecutionFailure("tool_outcome_unknown")
        }
        send(Tool.End(call.callId, if (result.isError) ToolStatus.Error else ToolStatus.Success))
        return result
    }
}
