package org.koaks.framework

import org.koaks.ai.ModelRequest
import org.koaks.ai.ModelResponse
import org.koaks.ai.ToolCallBlock
import org.koaks.ai.ToolResultBlock
import org.koaks.ai.UserMessage
import org.koaks.common.annotation.KoaksDSL

/**
 * Reusable hook registration for plugins that need an input of type [I].
 * The agent can serve concurrent requests, so keep request data in the callback context.
 */
fun interface Plugin<I : Any> {
    /** Registers callbacks at agent construction time, before any request data exists. */
    fun install(hooks: Hooks<I>)
}

/** Outcome of the current hook stage. A successful model call can still lead to a failed turn. */
enum class HookStatus { Completed, Incomplete, Failed, Skipped, Cancelled }

/** Controls available to a callback before its stage starts. */
open class ExecutionBefore<C : Any> internal constructor(
    val context: AgentContext<C>,
    val events: ExecutionEvents,
) {
    /** Stops execution and unwinds entered hooks before returning [ExecutionResult.Stopped] to the caller. */
    fun stop(reason: String): Nothing = throw StopExecution(reason)
}

/** A candidate turn with history loaded and the model request still unset. */
class TurnBefore<C : Any> internal constructor(
    context: AgentContext<C>,
    events: ExecutionEvents,
    private val draft: TurnState,
) : ExecutionBefore<C>(context, events) {
    /** Appends instructions for this request only. The source label is public. */
    fun addContext(text: String, source: String = "hook", estimatedTokens: Long? = null) =
        draft.addContext(listOf(text), source, estimatedTokens)

    /** One injection reports the number of nonblank parts and the optional estimate for the batch. */
    fun addContext(parts: List<String>, source: String = "hook", estimatedTokens: Long? = null) =
        draft.addContext(parts, source, estimatedTokens)

    /** Makes the tool available for this turn with the external value selected for this hook. */
    fun bindTool(tool: ToolDefinition<C, *>) = draft.bind(tool.bind(context.external))

    /**
     * Skip [count] messages from the original history for this request. The last call wins.
     * Start at a user message to keep exchanges intact. Zero restores the full history.
     */
    fun dropHistory(count: Int, reason: String? = null) {
        require(count in 0..draft.historySize && context.execution.messages[count] is UserMessage)
        draft.dropHistory(count, reason)
    }
}

/** Replace [request] for this call only. The next hook receives the value left on normal return. */
class ModelBefore<C : Any> internal constructor(
    context: AgentContext<C>,
    events: ExecutionEvents,
    var request: ModelRequest,
) : ExecutionBefore<C>(context, events)

/** A validated local call. [call] exposes the original model arguments. */
class ToolBefore<C : Any> internal constructor(
    val context: AgentContext<C>,
    val events: ExecutionEvents,
    val call: ToolCallBlock,
)

/** The final result is available unless cancellation or a collector failure interrupted delivery. */
class ExecutionAfter<C : Any>(
    val context: AgentContext<C>,
    val status: HookStatus,
    val result: ExecutionResult?,
)

/** Inspect [commitStatus] to determine whether this turn reached session storage. */
class TurnAfter<C : Any>(
    val context: AgentContext<C>,
    val status: HookStatus,
    val commitStatus: CommitStatus,
    val response: ModelResponse?,
    val toolResults: List<ToolResultBlock>,
)

/** [response] is present only when the model stream produced a valid final response. */
class ModelAfter<C : Any>(
    val context: AgentContext<C>,
    val status: HookStatus,
    val response: ModelResponse?,
)

/** Trusted hooks can inspect the paired result. Raw tool output stays out of public events. */
class ToolAfter<C : Any>(
    val context: AgentContext<C>,
    val status: HookStatus,
    val call: ToolCallBlock,
    val result: ToolResultBlock?,
)

/** One lifecycle block. Its cleanup becomes active when all its creation callbacks succeed. */
@KoaksDSL
class AgentHooks internal constructor() {
    internal val starts = mutableListOf<(AgentInfo) -> Unit>()
    internal val ends = mutableListOf<(AgentInfo) -> Unit>()

    /** Runs once at construction, after the loop has captured its hook registrations. */
    fun created(block: (AgentInfo) -> Unit) { starts += block }

    /** Runs in reverse order on close or if a later block fails to initialize. */
    fun closed(block: (AgentInfo) -> Unit) { ends += block }
}

/**
 * Each block accepts at most one [before] and one [after]. Either can be omitted.
 * Blocks enter in declaration order and exit in reverse order, including on early termination.
 */
@KoaksDSL
class CallHooks<B, A> internal constructor() {
    internal var enter: (suspend (B) -> Unit)? = null
        private set
    internal var exit: (suspend (A) -> Unit)? = null
        private set

    /** Runs before the stage action. Stopping here skips all later blocks in the stage. */
    fun before(block: suspend (B) -> Unit) {
        require(enter == null) { "Duplicate before callback" }
        enter = block
    }

    /** Runs once if this block was entered, even if its own [before] stopped or failed. */
    fun after(block: suspend (A) -> Unit) {
        require(exit == null) { "Duplicate after callback" }
        exit = block
    }
}

/** Registration is shared. The selected plugin input and callback state belong to one execution. */
@KoaksDSL
class Hooks<C : Any> {
    internal val lifecycle = mutableListOf<AgentHooks>()
    internal val registrations = mutableListOf<(C, ExecutionState) -> Unit>()

    /** Observes creation and closure of the agent, independently of its executions. */
    fun onAgent(block: AgentHooks.() -> Unit) {
        lifecycle += AgentHooks().apply(block)
    }

    /** Wraps an invocation of the loop, starting before it reads history. */
    fun onExecution(block: CallHooks<ExecutionBefore<C>, ExecutionAfter<C>>.() -> Unit) =
        register(
            block, ExecutionHooks::execution,
            before = { ExecutionBefore(it, events) },
            after = { context, status -> ExecutionAfter(context, status, result) },
        )

    /** Wraps a candidate turn from request preparation through its commit decision. */
    fun onTurn(block: CallHooks<TurnBefore<C>, TurnAfter<C>>.() -> Unit) =
        register(
            block, ExecutionHooks::turn,
            before = { TurnBefore(it, events, currentTurn) },
            after = { context, status ->
                TurnAfter(
                    context, status, currentTurn.commitStatus, currentTurn.response,
                    java.util.List.copyOf(currentTurn.results),
                )
            },
        )

    /** Wraps one model call, including collection of the entire response stream. */
    fun onModel(block: CallHooks<ModelBefore<C>, ModelAfter<C>>.() -> Unit) =
        register(
            block, ExecutionHooks::model,
            before = { ModelBefore(it, events, currentTurn.candidate) },
            accept = { currentTurn.candidate = it.request },
            after = { context, status -> ModelAfter(context, status, currentTurn.response) },
        )

    /** Wraps execution of one validated local tool call. */
    fun onTool(block: CallHooks<ToolBefore<C>, ToolAfter<C>>.() -> Unit) =
        register(
            block, ExecutionHooks::tool,
            before = { ToolBefore(it, events, checkNotNull(currentTurn.currentToolCall)) },
            after = { context, status ->
                ToolAfter(context, status, checkNotNull(currentTurn.currentToolCall), currentTurn.currentToolResult)
            },
        )

    /** Evaluates [select] once per execution and shares that input across the plugin's callbacks. */
    fun <I : Any> plugin(plugin: Plugin<I>, select: (C) -> I) {
        val hooks = Hooks<I>()
        plugin.install(hooks)
        lifecycle += hooks.lifecycle
        val pluginRegistrations = hooks.registrations.toList()
        registrations += { external, state ->
            val input = select(external)
            pluginRegistrations.forEach { register -> register(input, state) }
        }
    }

    private fun <B, A> register(
        block: CallHooks<B, A>.() -> Unit,
        stage: (ExecutionHooks) -> HookChain,
        before: ExecutionState.(AgentContext<C>) -> B,
        after: ExecutionState.(AgentContext<C>, HookStatus) -> A,
        accept: ExecutionState.(B) -> Unit = {},
    ) {
        val callbacks = CallHooks<B, A>().apply(block)
        val enter = callbacks.enter
        val exit = callbacks.exit
        registrations += { external, state ->
            // Read the snapshot at callback time so after hooks see updates made by the stage.
            stage(state.hooks).add(
                {
                    if (enter != null) {
                        val call = state.before(AgentContext(state.context, external))
                        enter(call)
                        state.accept(call)
                    }
                },
                { status -> exit?.invoke(state.after(AgentContext(state.context, external), status)) },
            )
        }
    }
}
