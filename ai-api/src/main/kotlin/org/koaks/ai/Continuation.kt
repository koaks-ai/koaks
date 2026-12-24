package org.koaks.ai

/**
 * A private key owned by one adapter. Keep it stable across requests for the same protocol.
 * Store only immutable, message-local data, never credentials or a reference to the client.
 */
class ContinuationKey<T : Any> {
    fun bind(value: T, required: Boolean = false): ModelContinuation =
        ModelContinuation(this, value, required)

    /** Another protocol may ignore optional hints, but must not silently lose required history. */
    @Suppress("UNCHECKED_CAST")
    fun read(message: AssistantMessage): T? {
        val continuation = message.continuation ?: return null
        if (continuation.key === this) return continuation.value as T
        if (continuation.required) throw ModelProtocolException("Incompatible protocol continuation")
        return null
    }
}

/** Opaque replay data attached to the finished message, never emitted as a content event. */
class ModelContinuation internal constructor(
    internal val key: ContinuationKey<*>,
    internal val value: Any,
    internal val required: Boolean,
) {
    override fun toString(): String = "ModelContinuation(redacted)"
}
