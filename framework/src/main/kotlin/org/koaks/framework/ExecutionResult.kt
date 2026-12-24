package org.koaks.framework

import org.koaks.ai.FinishReason
import org.koaks.ai.ImageBlock
import org.koaks.ai.Usage

/** Outcome of a started turn, reported by [Turn.End]. */
enum class TurnStatus { Completed, Incomplete, Failed }

/**
 * Whether a turn reached session storage. [NotRequired] means the execution has no session.
 * [NotCommitted] means no write was attempted. [Conflict] indicates a stale session version.
 * [Unknown] requires checking the store before retrying because the write may have succeeded.
 */
enum class CommitStatus { NotRequired, NotCommitted, Committed, Conflict, Failed, Unknown }

/**
 * Outcome carried by [Execution.End]. Cancellation and collector exceptions propagate separately.
 * [completedTurns] counts successful turns, including those completed without session storage.
 */
sealed class ExecutionResult(
    val executionId: String,
    val completedTurns: Int,
    val usage: Usage?,
    /** False if any model call omitted usage, even when other calls reported counts. */
    val usageComplete: Boolean,
) {
    // Extract only public statistics. An event must not retain the request or conversation.
    protected constructor(context: ExecutionContext) : this(
        context.ref.executionId, context.completedTurns, context.usage, context.usageComplete,
    )

    /** The final answer, excluding text from intermediate tool turns. */
    class Completed internal constructor(
        context: ExecutionContext,
        val text: String,
        images: List<ImageBlock>,
    ) : ExecutionResult(context) {
        /** Generated images from this execution only. Excludes inputs, history and previews. */
        val images: List<ImageBlock> = java.util.List.copyOf(images)
    }

    /** A hook deliberately ended execution with the supplied reason. */
    class Stopped internal constructor(context: ExecutionContext, val reason: String) : ExecutionResult(context)

    /** Partial text is available for display. This turn did not enter conversation history. */
    class Incomplete internal constructor(
        context: ExecutionContext,
        val text: String,
        val reason: FinishReason,
        images: List<ImageBlock>,
    ) : ExecutionResult(context) {
        val images: List<ImageBlock> = java.util.List.copyOf(images)
    }

    /**
     * [executedCallIds] identifies calls started in the uncommitted turn, in dispatch order.
     * Check external state before repeating a call when [unknownCallId] is present.
     */
    class Failed(
        executionId: String,
        val reason: String,
        usage: Usage? = null,
        completedTurns: Int = 0,
        usageComplete: Boolean = false,
        val executedCallIds: List<String> = emptyList(),
        val unknownCallId: String? = null,
    ) : ExecutionResult(executionId, completedTurns, usage, usageComplete)
}
