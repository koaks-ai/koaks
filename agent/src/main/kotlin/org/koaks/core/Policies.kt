package org.koaks.core

import org.koaks.ai.ModelRequest
import org.koaks.common.annotation.KoaksDSL
import org.koaks.framework.Plugin

/** Limits apply independently to each execution. A completed tool turn consumes one turn. */
@KoaksDSL
class LimitsScope internal constructor() {
    var maxTurns: Int = 1024
    var maxTotalTokens: Long? = null

    /** Estimate input after request rewrites, including instructions and tool schemas. */
    var estimateInputTokens: ((ModelRequest) -> Long?)? = null

    /** Stop if the input estimate or a previous usage report is missing. */
    var strict: Boolean = false

    internal fun turnLimit(): Plugin<Unit> {
        val turns = maxTurns
        require(turns >= 0) { "limits.maxTurns must be non-negative" }
        return Plugin { hooks ->
            hooks.onTurn {
                before { if (it.context.execution.completedTurns >= turns) it.stop("turn_limit") }
            }
        }
    }

    internal fun tokenBudget(): Plugin<Unit>? {
        val budget = maxTotalTokens ?: return null
        val estimate = estimateInputTokens
        val strictMode = strict
        require(budget >= 0) { "limits.maxTotalTokens must be non-negative" }
        return Plugin { hooks ->
            hooks.onModel {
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
                    val cap = call.request.maxOutputTokens ?: Int.MAX_VALUE
                    call.request = call.request.copy(maxOutputTokens = minOf(remaining, cap.toLong()).toInt())
                }
            }
        }
    }
}
