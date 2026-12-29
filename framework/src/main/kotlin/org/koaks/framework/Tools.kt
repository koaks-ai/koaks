package org.koaks.framework

import org.koaks.ai.ToolSchema
import org.koaks.common.annotation.KoaksDSL

/**
 * A tool declaration. Decoding must be side-effect free. Throw [IllegalArgumentException] for
 * invalid arguments so the loop can pair the error with its call before execution.
 */
class ToolDefinition<C : Any, I : Any>(
    val schema: ToolSchema,
    private val decode: (String) -> I,
    private val execute: suspend ToolContext<C>.(I) -> String,
) {
    internal fun bind(external: C) = BoundTool(schema) { json ->
        val input = decode(json)
        PreparedTool { snapshot, id, events ->
            ToolContext(AgentContext(snapshot, external), id, events).execute(input)
        }
    }
}

internal class BoundTool(val schema: ToolSchema, val prepare: (String) -> PreparedTool)

internal fun interface PreparedTool {
    suspend fun invoke(snapshot: ExecutionContext, callId: String, events: ExecutionEvents): String
}

/** Available during tool execution. Report progress from the calling coroutine. */
@KoaksDSL
class ToolContext<C : Any> internal constructor(
    val context: AgentContext<C>,
    val callId: String,
    val events: ExecutionEvents,
) {
    /** Sends a public, application-redacted summary to the collector. */
    suspend fun progress(summary: String) = events.toolProgress(callId, summary)

    /** Reports a known business error that the model can recover from. */
    fun fail(message: String): Nothing = throw ToolFailure(message)
}

internal class ToolFailure(val detail: String) : RuntimeException(null, null, false, false)

/** Failed is a known business error, Skipped never started, and Unknown stops the execution. */
enum class ToolStatus { Success, Failed, Skipped, Unknown }
