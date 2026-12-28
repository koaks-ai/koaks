package org.koaks.ai.providers.protocol

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.koaks.ai.*

/** Wire-specific mapping only. Clients choose the endpoint, authentication and lifetime. */
internal interface Protocol {
    val id: String
    val path: String
    fun encode(model: String, request: ModelRequest, limit: Int?): String
    fun decoder(sink: ModelEventSink): Decoder<*>
}

internal abstract class Decoder<F : Any>(
    protected val sink: ModelEventSink,
    private val serializer: DeserializationStrategy<F>,
    private val json: Json = incomingJson,
) {
    protected var terminal: ModelFinish? = null
    private var ordinal = 0

    suspend fun accept(data: String, event: String? = null) {
        expect(terminal == null, "Unexpected frame after completion")
        if (data == "[DONE]") {
            done()
            return
        }
        val frame = json.decodeFrame(serializer, data, event)
        if (frame == null) terminal = ModelFinish(FinishReason.Error)
        else decode(frame)
    }

    protected abstract suspend fun decode(frame: F)
    protected open fun done(): Unit = malformed("Unexpected completion marker")

    fun finish(): ModelFinish = terminal ?: malformed("Stream closed without a final status")

    protected suspend fun text(reasoning: Boolean = false): TextStream {
        val id = "block-" + ordinal++
        sink.emit(if (reasoning) ModelEvent.ReasoningStart(id) else ModelEvent.TextStart(id))
        return TextStream(id, reasoning, sink)
    }

    protected suspend fun tool(id: String, name: String, executor: ToolExecutor = ToolExecutor.Local): ToolStream {
        expect(id.isNotBlank() && name.isNotBlank(), "Incomplete tool identity")
        sink.emit(ModelEvent.ToolCallStart(id, name, executor))
        return ToolStream(id, name, executor, sink)
    }
}

/** Translate protocol updates to model events. The response fold owns the text buffer. */
internal class TextStream(
    private val id: String,
    private val reasoning: Boolean,
    private val sink: ModelEventSink,
) {
    suspend fun append(fragment: String) {
        sink.emit(if (reasoning) ModelEvent.ReasoningDelta(id, fragment) else ModelEvent.TextDelta(id, fragment))
    }

    suspend fun end(full: String? = null): String =
        if (reasoning) sink.endReasoning(id, full) else sink.endText(id, full)
}

internal class ToolStream(
    val id: String,
    val name: String,
    val executor: ToolExecutor,
    private val sink: ModelEventSink,
) {
    private val fragments = StringBuilder()
    val hasArguments: Boolean get() = fragments.isNotEmpty()

    suspend fun append(fragment: String) {
        fragments.append(fragment)
        sink.emit(ModelEvent.ToolCallDelta(id, fragment, executor))
    }

    suspend fun end(full: String? = null): JsonObject? {
        val input = full ?: fragments.toString()
        val parsed = parseObject(input)
        expect(parsed != null || executor == ToolExecutor.Local, "Malformed hosted tool input")
        val call = ToolCallBlock(id, name, if (parsed == null) null else input, executor)
        sink.emit(ModelEvent.ToolCallEnd(call))
        return parsed
    }
}

internal fun malformed(message: String): Nothing = throw ModelProtocolException(message)

internal fun expect(condition: Boolean, message: String) {
    if (!condition) malformed(message)
}

internal fun Int.checkedIndex(): Int = also { expect(it >= 0, "Invalid index") }
