package examples

import kotlinx.serialization.json.JsonPrimitive
import org.koaks.ai.ImageBlock
import org.koaks.ai.MediaSource
import org.koaks.ai.Usage
import org.koaks.framework.*
import kotlin.time.TimeSource

/** One printer per execution. Print immediately, including each individual delta. */
internal class AgentEventPrinter {
    private val start = TimeSource.Monotonic.markNow()

    fun print(event: AgentEvent) = println(event.formatEvent(start.elapsedNow().inWholeMilliseconds))
}

internal fun AgentEvent.formatEvent(elapsedMs: Long): String = buildString {
    val rule = "─".repeat(101)
    fun row(number: String, elapsed: String, turn: String, event: String): String =
        "│  ${number.padEnd(4)} ${elapsed.padStart(9)}   ${turn.padEnd(5)}  ${event.padEnd(20)}  "

    if (payload == ExecutionStart) {
        appendLine("╭─ Koaks · AgentEvent ".padEnd(rule.length + 1, '─'))
        appendLine(row("#", "Elapsed", "Turn", "Event") + "Details")
    }
    if (payload == ExecutionStart || payload == TurnStart || payload is ExecutionEnd) appendLine("├$rule")

    val label = row(
        seq.toString().padStart(3, '0'), "$elapsedMs ms", turn?.let { "T$it" } ?: "—", payload.javaClass.simpleName,
    )
    val details = details().replace("\n", "\n│" + " ".repeat(label.length - 1))
    append((label + details).trimEnd())
    if (payload is ExecutionEnd) append("\n╰$rule")
}

private fun AgentEvent.details(): String = when (val p = payload) {
    ExecutionStart -> buildString {
        append("agent=${source.agentId}  executionId=${source.executionId}")
        source.sessionId?.let { append("\nsessionId=$it") }
        source.parent?.let { append("\nparent=$it") }
    }
    is ExecutionProgress -> buildString {
        append(JsonPrimitive(p.summary))
        p.completed?.let { append("  completed=$it") }
        p.total?.let { append("  total=$it") }
    }
    is ExecutionEnd -> p.result.describe()
    TurnStart -> ""
    is TurnEnd -> "status=${p.status}  commit=${p.commitStatus}\n${p.usage.describe()}"
    is ContextInjected -> "source=${p.source}  count=${p.count}" +
        (p.estimatedTokens?.let { "  estimatedTokens=$it" } ?: "")
    is ContextTrimmed -> "removed=${p.removedMessages}  remaining=${p.remainingMessages}" + reason(p.reason)
    is ModelStart -> "provider=${p.provider}  model=${p.modelId}"
    is ModelEnd -> "status=${p.status}" + reason(p.reason?.name) + "\n" + p.usage.describe()
    is TextStart -> "blockId=${p.blockId}"
    is TextDelta -> "blockId=${p.blockId}  text=${JsonPrimitive(p.text)}"
    is TextEnd -> "blockId=${p.blockId}  text=${JsonPrimitive(p.text)}"
    is ReasoningStart -> "blockId=${p.blockId}"
    is ReasoningDelta -> "blockId=${p.blockId}  text=${JsonPrimitive(p.text)}"
    is ReasoningEnd -> "blockId=${p.blockId}  text=${JsonPrimitive(p.text)}"
    is ImageStart -> "blockId=${p.blockId}"
    is ImagePreview -> "blockId=${p.blockId}  index=${p.index}  image=${p.image.describe()}"
    is ImageEnd -> "blockId=${p.blockId}  image=${p.image.describe()}"
    is ToolInputStart -> "callId=${p.callId}  name=${p.name}"
    // These examples use public coordinates and a sample SKU. Redact sensitive inputs in production.
    is ToolInputDelta -> "callId=${p.callId}  delta=${JsonPrimitive(p.delta)}"
    is ToolInputEnd -> "callId=${p.callId}"
    is ToolStart -> "callId=${p.callId}  name=${p.name}"
    is ToolProgress -> "callId=${p.callId}  summary=${JsonPrimitive(p.summary)}"
    is ToolEnd -> "callId=${p.callId}  name=${p.name}  status=${p.status}" + reason(p.reason)
    is InteractionRequested -> "callId=${p.callId}  name=${p.name}\ninteractionId=${p.interactionId}"
    is InteractionResolved -> "callId=${p.callId}  status=${p.status}\ninteractionId=${p.interactionId}"
    is Custom -> "name=${p.name}  data=${p.data}"
}

private fun reason(value: String?) = value?.let { "  reason=$it" } ?: ""

private fun Usage?.describe(): String {
    val usage = this ?: return "tokens unavailable"
    return buildString {
        append("tokens  in=${usage.inputTokens}  out=${usage.outputTokens}")
        usage.cacheReadInputTokens?.let { append("  cacheRead=$it") }
        usage.cacheWriteInputTokens?.let { append("  cacheWrite=$it") }
        usage.reasoningTokens?.let { append("  reasoning=$it") }
    }
}

private fun ImageBlock.describe(): String = when (val media = source) {
    is MediaSource.Inline -> "${media.mediaType} (${media.bytes().size} bytes)"
    is MediaSource.FileId -> "FileId(${media.id})"
    is MediaSource.Url -> "Url(${media.url.substringBefore('?').substringBefore('#')})"
}

private fun ExecutionResult.describe(): String = buildString {
    append("status=${this@describe.javaClass.simpleName}  completedTurns=$completedTurns")
    append("\n${usage.describe()}  usageComplete=$usageComplete")
    when (val result = this@describe) {
        is ExecutionResult.Completed -> {
            append("\ntext=${JsonPrimitive(result.text)}")
            if (result.images.isNotEmpty()) append("\nimages=${result.images.map { it.describe() }}")
        }
        is ExecutionResult.Incomplete -> {
            append("\nreason=${result.reason}  text=${JsonPrimitive(result.text)}")
            if (result.images.isNotEmpty()) append("\nimages=${result.images.map { it.describe() }}")
        }
        is ExecutionResult.Stopped -> append("\nreason=${result.reason}")
        is ExecutionResult.Failed -> {
            append("\nreason=${result.reason}  executedCallIds=${result.executedCallIds}")
            result.unknownCallId?.let { append("  unknownCallId=$it") }
        }
    }
}
