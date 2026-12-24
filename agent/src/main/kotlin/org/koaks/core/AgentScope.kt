package org.koaks.core

import org.koaks.ai.Model
import org.koaks.ai.ReasoningEffort
import org.koaks.framework.AgentInfo
import org.koaks.framework.AgentLoop
import org.koaks.framework.Hooks
import org.koaks.framework.KoaksDSL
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
    private var permissions: PermissionsScope<C>? = null
    private var limits: LimitsScope? = null
    private var segments: InstructionsScope<C>? = null
    private var owner: ((C) -> SessionOwner)? = null
    private var configuredModel: Model? = null

    /** Stable component of the session key. Required when [sessionScope] is configured. */
    var id: String = ""

    /** Applied to each model call. An onModel.before hook can override it for a single turn. */
    var reasoningEffort: ReasoningEffort? = null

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

    /** Apply the same authorization and confirmation rules to all local tool sources. */
    fun permissions(block: PermissionsScope<C>.() -> Unit) {
        require(permissions == null) { "Duplicate permissions" }
        permissions = PermissionsScope<C>().apply(block)
    }

    /** Customize the default 20-turn bound and optional token budget. */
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
    fun hooks(block: Hooks<C>.() -> Unit) { extensions += block }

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
        reasoningEffort?.let { effort ->
            registry.onModel { before { it.reasoningEffort = effort } }
        }
        registry.plugin((limits ?: LimitsScope()).plugin()) { Unit }
        segments?.install(registry)
        registry.plugin(tools.plugin()) { it }
        permissions?.let { registry.plugin(it.plugin()) { Unit } }
        extensions.forEach { register -> registry.register() }
        return DefaultAgent(AgentLoop(info, model, registry, permissions?.confirmation()), runtime, owner)
    }
}
