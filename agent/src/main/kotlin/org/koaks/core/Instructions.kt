package org.koaks.core

import org.koaks.common.annotation.KoaksDSL
import org.koaks.framework.AgentContext
import org.koaks.framework.ExecutionContext
import org.koaks.framework.Hooks
import org.koaks.framework.Plugin

/** Input available to a dynamic instruction at the start of the first turn. */
@KoaksDSL
class InstructionContext<C : Any> internal constructor(val context: AgentContext<C>)

/** Static and dynamic instruction segments retain their declaration order. */
@KoaksDSL
class InstructionsScope<C : Any> internal constructor() {
    private val parts = mutableListOf<suspend InstructionContext<C>.() -> String>()

    operator fun String.unaryPlus() {
        val text = this
        parts += { text }
    }

    fun dynamic(block: suspend InstructionContext<C>.() -> String) {
        parts += block
    }

    internal fun install(hooks: Hooks<C>) {
        val segments = parts.toList()
        val plugin = Plugin<Instructions<C>> { registry ->
            registry.onTurn {
                before { turn ->
                    turn.addContext(turn.context.external.resolve(turn.context.execution), source = "instructions")
                }
            }
        }
        hooks.plugin(plugin) { external -> Instructions(external, segments) }
    }

    // The selector creates a separate cache for each execution, including concurrent requests.
    private class Instructions<C : Any>(
        val external: C,
        val parts: List<suspend InstructionContext<C>.() -> String>,
    ) {
        private var resolved: List<String>? = null

        suspend fun resolve(execution: ExecutionContext): List<String> {
            resolved?.let { return it }
            val scope = InstructionContext(AgentContext(execution, external))
            return parts.map { it(scope) }.also { resolved = it }
        }
    }
}
