package org.koaks.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer
import org.koaks.ai.ToolSchema
import org.koaks.common.annotation.KoaksDSL
import org.koaks.framework.Plugin
import org.koaks.framework.ToolDefinition
import org.koaks.framework.ToolContext

/** Declares tools once. The plugin binds their executors to the current caller on each turn. */
@KoaksDSL
class ToolScope<C : Any> internal constructor() {
    private val tools = linkedMapOf<String, ToolDefinition<C, *>>()

    /** A no-argument tool accepts the empty JSON object. */
    fun tool(name: String, description: String, execute: suspend ToolContext<C>.() -> String) {
        tool(ToolDefinition(ToolSchema(name, description), { input ->
            val args = Json.parseToJsonElement(input)
            require(args is JsonObject && args.isEmpty())
        }) { execute() })
    }

    /** Derives the schema and decoder from the same Kotlin serializer. */
    inline fun <reified I : Any> tool(
        name: String,
        description: String,
        noinline execute: suspend ToolContext<C>.(I) -> String,
    ) = typed(name, description, serializer<I>(), execute)

    @PublishedApi
    internal fun <I : Any> typed(
        name: String,
        description: String,
        serializer: KSerializer<I>,
        execute: suspend ToolContext<C>.(I) -> String,
    ) {
        val schema = ToolSchema(name, description, parameterSchema(serializer.descriptor))
        tool(ToolDefinition(schema, { Json.decodeFromString(serializer, it) }, execute))
    }

    /** Registers a reusable tool definition with a custom input decoder. */
    fun tool(definition: ToolDefinition<C, *>) {
        val name = definition.schema.name
        require(tools.putIfAbsent(name, definition) == null) { "Duplicate tools.$name" }
    }

    internal fun plugin(): Plugin<C> {
        val toolDefinitions = tools.values.toList()
        return Plugin { hooks ->
            if (toolDefinitions.isNotEmpty()) hooks.onTurn {
                before { turn -> toolDefinitions.forEach(turn::bindTool) }
            }
        }
    }
}
