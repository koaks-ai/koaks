package org.koaks.core

import kotlinx.coroutines.withTimeoutOrNull
import org.koaks.ai.ModelRequest
import org.koaks.framework.ApprovalRequest
import org.koaks.framework.KoaksDSL
import org.koaks.framework.Plugin
import kotlin.time.Duration.Companion.milliseconds

/** Limits apply independently to each execution. A completed tool turn consumes one turn. */
@KoaksDSL
class LimitsScope internal constructor() {
    var maxTurns: Int = 1024
    var maxTotalTokens: Long? = null

    /** Optional model-specific estimate for the assembled request, including instructions and schemas. */
    var estimateInputTokens: ((ModelRequest) -> Long?)? = null

    /** Stop if the input estimate or a previous usage report is missing. */
    var strict: Boolean = false

    internal fun plugin(): Plugin<Unit> {
        val turns = maxTurns
        val budget = maxTotalTokens
        val estimate = estimateInputTokens
        val strictMode = strict
        require(turns >= 0) { "limits.maxTurns must be non-negative" }
        require(budget == null || budget >= 0) { "limits.maxTotalTokens must be non-negative" }
        return Plugin { hooks ->
            hooks.onTurn {
                before { if (it.context.execution.completedTurns >= turns) it.stop("turn_limit") }
            }
            if (budget != null) hooks.onModel {
                before { call ->
                    val execution = call.context.execution
                    val usage = execution.usage
                    val input = estimate?.invoke(call.request)
                    if (strictMode && (!execution.usageComplete || input == null)) call.stop("usage_unknown")
                    require(input == null || input >= 0) { "Negative input estimate" }
                    var remaining = budget
                    for (tokens in listOfNotNull(usage?.inputTokens, usage?.outputTokens, input)) {
                        if (tokens >= remaining) call.stop("token_limit")
                        remaining -= tokens
                    }
                    if (remaining == 0L) call.stop("token_limit")
                    call.limitOutputTokens(remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                }
            }
        }
    }
}

/** Permission rules run for every valid local call, including tools bound by other plugins. */
@KoaksDSL
class PermissionsScope<C : Any> internal constructor() {
    private val denied = mutableSetOf<String>()
    private val guarded = mutableSetOf<String>()
    var handler: (suspend (ApprovalRequest<C>) -> Boolean)? = null
    var timeoutMillis: Long? = null

    fun deny(vararg names: String) { denied.addAll(names) }
    fun requireApproval(vararg names: String) { guarded.addAll(names) }

    internal fun plugin(): Plugin<Unit> {
        val blocked = denied.toSet()
        val approval = guarded.toSet()
        return Plugin { hooks ->
            if (blocked.isNotEmpty() || approval.isNotEmpty()) hooks.onTool {
                before { call ->
                    if (call.name in blocked) call.deny()
                    if (call.name in approval) call.requireApproval()
                }
            }
        }
    }

    // Preserve a timeout as null so the loop can distinguish it from a negative answer.
    internal fun confirmation(): (suspend (ApprovalRequest<C>) -> Boolean?)? {
        val timeout = timeoutMillis ?: return handler
        require(timeout > 0) { "permissions.timeoutMillis must be positive" }
        val confirm = handler ?: return null
        return { request -> withTimeoutOrNull(timeout.milliseconds) { confirm(request) } }
    }
}
