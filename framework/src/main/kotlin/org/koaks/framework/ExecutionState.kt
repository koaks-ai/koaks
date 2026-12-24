package org.koaks.framework

import org.koaks.ai.ImageBlock

/** Mutable state for one [AgentLoop.execute] call. Callbacks see snapshots through [context]. */
internal class ExecutionState(var context: ExecutionContext) {
    val images = mutableListOf<ImageBlock>()
    val hooks = ExecutionHooks()
    lateinit var currentTurn: TurnState
    var result: ExecutionResult? = null
}
