package org.koaks.framework

import org.koaks.ai.Message
import org.koaks.ai.ModelInfo
import org.koaks.ai.ModelRequest
import org.koaks.ai.Usage
import org.koaks.ai.UserMessage

/** Agent identity available to lifecycle callbacks even when no execution is active. */
data class AgentInfo(val id: String)

/** Stable identity shared by the runtime, hook snapshots, and public events. */
data class ExecutionRef(
    val agentId: String,
    val executionId: String,
    val sessionId: String? = null,
    val parent: ParentExecution? = null,
)

/** A tool call is unique within its parent's turn. */
data class ParentExecution(val executionId: String, val turn: Int, val callId: String)

/**
 * Pairs the framework's [execution] snapshot with the caller's [external] data.
 * A plugin sees the value selected for it. Koaks passes this value by reference.
 */
data class AgentContext<out C : Any>(val execution: ExecutionContext, val external: C)

/**
 * Read-only view at the time a hook runs. Later stages receive new snapshots.
 *
 * @property ref Identifies the execution and optional session across all stages.
 * @property input The original user message. Read [UserMessage.text] for its text alone.
 * @property messages Initially contains only the input. History is prepended after execution checks,
 *   and the assistant's answer appears only after the turn commits.
 * @property model Read-only model identity, token limits and capabilities, available before history is loaded.
 * @property request The effective request, including reasoning effort and policy limits. Null before
 * model checks pass and outside the turn.
 * @property turn One-based candidate turn number, or null outside the turn.
 * @property completedTurns Number of turns successfully committed in this execution.
 * @property usage Known cumulative token totals, or null if no call has reported usage.
 * @property usageComplete False if any completed model response omitted its usage.
 */
data class ExecutionContext(
    val ref: ExecutionRef,
    val agent: AgentInfo,
    val input: UserMessage,
    val messages: List<Message>,
    val model: ModelInfo,
    val request: ModelRequest? = null,
    val turn: Int? = null,
    val completedTurns: Int = 0,
    val usage: Usage? = null,
    val usageComplete: Boolean = true,
)
