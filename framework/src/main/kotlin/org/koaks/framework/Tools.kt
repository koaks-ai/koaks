package org.koaks.framework

import org.koaks.ai.ToolCallBlock
import org.koaks.ai.ToolResultBlock
import org.koaks.ai.ToolSchema

/**
 * A tool declaration. Decoding must be side-effect free. Throw [IllegalArgumentException] for
 * invalid arguments so the loop can pair the error with its call before attempting approval.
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

/** Only available to the approved executor. Report progress from the calling coroutine. */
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
internal class ToolDenied(val reason: String) : RuntimeException(null, null, false, false)

/** Failed is a known business error, Skipped never started, and Unknown stops the execution. */
enum class ToolStatus { Success, Failed, Skipped, Unknown }

/** Arguments are fixed before authorization. The handler receives the application's full context. */
class ApprovalRequest<C : Any>(val context: AgentContext<C>, val call: ToolCallBlock) {
    val callId get() = call.callId
    val name get() = call.name
}

internal class ToolAttempt(val call: ToolCallBlock) {
    var requiresApproval = false
    var result: ToolResultBlock? = null

    fun deny(reason: String): Nothing {
        result = ToolResultBlock(call.callId, reason, isError = true)
        throw ToolDenied(reason)
    }
}

/** A validated local call. Any denial wins over all requests for confirmation. */
class ToolBefore<C : Any> internal constructor(
    val context: AgentContext<C>,
    val events: ExecutionEvents,
    private val attempt: ToolAttempt,
) {
    val call get() = attempt.call
    val name get() = call.name
    val callId get() = call.callId

    /** The reason is visible to event consumers. Use a public reason code. */
    fun deny(reason: String = "denied"): Nothing = attempt.deny(reason)

    /** Multiple hooks can request approval. The loop invokes the handler at most once per call. */
    fun requireApproval() {
        attempt.requiresApproval = true
    }
}

/** Trusted hooks can inspect the paired result. Raw tool output stays out of public events. */
class ToolAfter<C : Any>(
    val context: AgentContext<C>,
    val status: HookStatus,
    val call: ToolCallBlock,
    val result: ToolResultBlock?,
) {
    val name get() = call.name
    val callId get() = call.callId
}
