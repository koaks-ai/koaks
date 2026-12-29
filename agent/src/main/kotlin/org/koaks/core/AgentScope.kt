package org.koaks.core

import org.koaks.ai.Model
import org.koaks.common.annotation.KoaksDSL
import org.koaks.framework.AgentInfo
import org.koaks.framework.AgentLoop
import org.koaks.framework.Hooks
import org.koaks.framework.Plugin
import org.koaks.runtime.AgentRuntime
import org.koaks.runtime.SessionOwner

/** Builds an agent whose callers can omit the external context, as in `agent { model = llm }`. */
fun agent(runtime: AgentRuntime = AgentRuntime(), block: AgentScope<Unit>.() -> Unit): Agent<Unit> =
    agent<Unit>(runtime, block)

/**
 * Builds an agent that accepts [C] on each invocation. The configuration [block] runs once.
 * Share [runtime] across agents that need to coordinate access to the same sessions.
 */
@JvmName("typedAgent")
fun <C : Any> agent(runtime: AgentRuntime = AgentRuntime(), block: AgentScope<C>.() -> Unit): Agent<C> =
    AgentScope<C>().apply(block).build(runtime)

/** Collects the model, session policy, and callbacks used to build a reusable [Agent]. */
@KoaksDSL
class AgentScope<C : Any> internal constructor() {
    private val extensions = mutableListOf<Hooks<C>.() -> Unit>()
    private val tools = ToolScope<C>()
    private var limits: LimitsScope? = null
    private var segments: InstructionsScope<C>? = null
    private var owner: ((C) -> SessionOwner)? = null
    private var configuredModel: Model? = null

    /** Stable component of the session key. Required when [sessionScope] is configured. */
    var id: String = ""

    /** Shorthand for a single static instruction. */
    var instructions: String = ""
        set(value) {
            instructions { +value }
            field = value
        }

    /** Compose ordered instruction segments once per execution. */
    fun instructions(block: InstructionsScope<C>.() -> Unit) {
        require(segments == null) { "Duplicate instructions" }
        segments = InstructionsScope<C>().apply(block)
    }

    /** Multiple blocks contribute to the same tool registry. */
    fun tools(block: ToolScope<C>.() -> Unit) = tools.block()

    /** Configure the turn limit and optional token budget. */
    fun limits(block: LimitsScope.() -> Unit) {
        require(limits == null) { "Duplicate limits" }
        limits = LimitsScope().apply(block)
    }

    /** Set exactly once. Concurrent executions share this model instance. */
    var model: Model
        get() = requireNotNull(configuredModel) { "A model is required" }
        set(value) {
            require(configuredModel == null) { "Only one model may be configured" }
            configuredModel = value
        }

    /**
     * Derives the tenant and user from authenticated application data.
     * The runtime invokes [select] only for requests that supply a session ID.
     */
    fun sessionScope(select: (C) -> SessionOwner) {
        require(owner == null) { "Only one sessionScope may be configured" }
        owner = select
    }

    /** Registers callbacks that can access the caller's full application context. */
    fun hooks(block: Hooks<C>.() -> Unit) {
        extensions += block
    }

    /**
     * Installs [plugin] once and evaluates [select] once per execution that enters the loop.
     * The plugin receives the selected value as its external context and shares the execution snapshot.
     */
    fun <I : Any> plugin(plugin: Plugin<I>, select: (C) -> I) {
        hooks { plugin(plugin, select) }
    }

    internal fun build(runtime: AgentRuntime): Agent<C> {
        require(owner == null || id.isNotBlank()) { "A session requires a stable agent id" }
        val info = AgentInfo(id.ifBlank { "anonymous" })
        // Keep built-in policy order independent of the order of the DSL blocks.
        val registry = Hooks<C>()
        val policy = limits ?: LimitsScope()
        registry.plugin(policy.turnLimit()) { Unit }
        segments?.install(registry)
        registry.plugin(tools.plugin()) { it }
        extensions.forEach { register -> registry.register() }
        // Estimate the input once, after all plugins have had a chance to replace the request.
        policy.tokenBudget()?.let { registry.plugin(it) { Unit } }
        return DefaultAgent(AgentLoop(info, model, registry), runtime, owner)
    }
}
