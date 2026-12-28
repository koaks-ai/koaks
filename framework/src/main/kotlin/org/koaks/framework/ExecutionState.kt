package org.koaks.framework

import org.koaks.ai.ImageBlock

/** Mutable state for one [AgentLoop.execute] call. Callbacks see snapshots through [context]. */
internal class ExecutionState(
    var context: ExecutionContext,
    emit: suspend (Int?, EventPayload) -> Unit,
) {
    val images = mutableListOf<ImageBlock>()
    val hooks = ExecutionHooks()
    val emitter = AgentEventEmitter(emit) { if (context.request == null) null else context.turn }
    val events = emitter.events
    lateinit var currentTurn: TurnState
    var result: ExecutionResult? = null
}
