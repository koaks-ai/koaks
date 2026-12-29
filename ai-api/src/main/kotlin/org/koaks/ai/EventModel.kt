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

/** Accepts provider-neutral content in order. Each collection owns its [ResponseFold]. */
class ModelEventSink internal constructor(
    private val fold: ResponseFold,
    private val publish: suspend (ModelEvent.Content) -> Unit,
) {
    suspend fun emit(content: ModelEvent.Content) {
        fold.accept(content)?.let { start -> publish(start) }
        publish(content)
    }

    /** Close a text block using the provider's final value or the accumulated deltas. */
    suspend fun endText(blockId: String, text: String? = null): String {
        val value = text ?: fold.accumulatedText(blockId, reasoning = false)
        emit(ModelEvent.TextEnd(blockId, value))
        return value
    }

    /** Close a public reasoning summary using the same rules as [endText]. */
    suspend fun endReasoning(blockId: String, text: String? = null): String {
        val value = text ?: fold.accumulatedText(blockId, reasoning = true)
        emit(ModelEvent.ReasoningEnd(blockId, value))
        return value
    }
}

/**
 * Adapt an SDK or protocol decoder to [Model]. Each collection calls [produce] once with a new
 * sink. Return only when the protocol has confirmed completion. Throw on broken transport or EOF
 * without a finish signal. Cancellation and consumer exceptions must escape [produce] unchanged.
 * For calls without fragments, emit only [ModelEvent.ToolCallEnd]. The stream adds [ModelEvent.ToolCallStart].
 */
fun eventModel(
    ref: ModelRef,
    configure: ModelConfig.() -> Unit = {},
    produce: suspend ModelEventSink.(ModelRequest) -> ModelFinish,
): Model = EventModel(ref, ModelConfig().apply(configure), produce)

internal class EventModel(
    ref: ModelRef,
    config: ModelConfig,
    private val produce: suspend ModelEventSink.(ModelRequest) -> ModelFinish,
) : Model {
    override val info = config.snapshot(ref)
    private val defaultEffort = config.reasoningEffort

    override fun prepare(request: ModelRequest): ModelRequest =
        request.resolve(info.limits, defaultEffort)

    override fun stream(request: ModelRequest) = flow {
        val effective = prepare(request)
        info.capabilities.checkInput(effective)
        val fold = ResponseFold()
        val sink = ModelEventSink(fold) { emit(it) }
        val finish = sink.produce(effective)
        emit(ModelEvent.End(fold.complete(finish)))
    }
}
