package org.koaks.framework

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

/** Hooks and tools can only report application events from the current coroutine. */
class ExecutionEvents internal constructor(private val send: suspend (EventPayload) -> Unit) {
    suspend fun progress(summary: String, completed: Int? = null, total: Int? = null) {
        require(completed == null || completed >= 0)
        require(total == null || total >= 0)
        require(completed == null || total == null || completed <= total)
        send(ExecutionProgress(summary, completed, total))
    }

    suspend fun emitCustom(name: String, data: JsonElement = JsonNull) {
        require(name.isNotBlank())
        send(Custom(name, data))
    }

    internal suspend fun toolProgress(callId: String, summary: String) = send(ToolProgress(callId, summary))
}

/** Preserve the collector's original exception across model, tool and hook error boundaries. */
internal class DeliveryFailure(val original: Exception) : RuntimeException(original)

/** Per execution. The runtime supplies the envelope and sequence number. */
internal class AgentEventEmitter(
    private val emit: suspend (Int?, EventPayload) -> Unit,
    private val activeTurn: () -> Int?,
) {
    val events = ExecutionEvents(::send)

    suspend fun sendAll(payloads: List<EventPayload>) {
        for (payload in payloads) send(payload)
    }

    suspend fun send(payload: EventPayload) {
        val turn = if (payload is ExecutionProgress) null else activeTurn()
        try {
            emit(turn, payload)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            throw DeliveryFailure(error)
        }
    }
}
