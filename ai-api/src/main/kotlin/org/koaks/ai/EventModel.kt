package org.koaks.ai

import kotlinx.coroutines.flow.flow

/** The provider returned an inconsistent or incomplete stream. Never include raw frames in errors. */
class ModelProtocolException(message: String) : IllegalStateException(message)

internal fun checkProtocol(valid: Boolean, message: String) {
    if (!valid) throw ModelProtocolException(message)
}

/** The final status of a single request, after any trailing usage frames have arrived. */
class ModelFinish(
    val finish: FinishReason,
    val usage: Usage? = null,
    val rawFinish: String? = null,
    val continuation: ModelContinuation? = null,
)

/** Emit content sequentially in the collecting coroutine. The factory owns the terminal event. */
fun interface ModelEventSink {
    suspend fun emit(content: ModelEvent.Content)
}

/**
 * Adapt an SDK or protocol decoder to [Model]. Each collection calls [produce] once with a new
 * sink. Return only when the protocol has confirmed completion. Throw on broken transport or EOF
 * without a finish signal. Cancellation and consumer exceptions must escape [produce] unchanged.
 */
fun eventModel(
    ref: ModelRef,
    produce: suspend ModelEventSink.(ModelRequest) -> ModelFinish,
): Model = object : Model {
    override val ref = ref

    override fun stream(request: ModelRequest) = flow {
        val fold = ResponseFold()
        val sink = ModelEventSink { event ->
            fold.accept(event)
            emit(event)
        }
        val finish = sink.produce(request)
        emit(ModelEvent.End(fold.complete(finish)))
    }
}
