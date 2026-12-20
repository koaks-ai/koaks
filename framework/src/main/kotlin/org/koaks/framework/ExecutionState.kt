package org.koaks.framework

/** Mutable state for one [AgentLoop.execute] call. Callbacks see snapshots through [context]. */
internal class ExecutionState(var context: ExecutionContext) {
    val hooks = ExecutionHooks()
    lateinit var currentTurn: TurnState
    var result: ExecutionResult? = null
}
