package examples

import kotlinx.coroutines.flow.onEach
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.koaks.ai.AssistantMessage
import org.koaks.ai.Model
import org.koaks.ai.ModelEvent
import org.koaks.ai.ModelRequest
import org.koaks.ai.ReasoningEffort
import org.koaks.ai.UserMessage
import org.koaks.ai.providers.OpenAI
import org.koaks.core.agent
import org.koaks.core.stream
import org.koaks.framework.AgentEvent
import org.koaks.framework.ExecutionEnd
import org.koaks.framework.ExecutionResult
import org.koaks.framework.TurnOutput
import org.koaks.runtime.AgentRuntime
import org.koaks.runtime.CommittedTurn
import org.koaks.runtime.InMemorySessionStore
import org.koaks.runtime.SessionKey
import org.koaks.runtime.SessionOwner

@Serializable
private data class StockQuery(val sku: String)

suspend fun main(args: Array<String>) {
    require(args.all { it in setOf("--scripted", "--show-model", "--show-hooks") }) {
        "Usage: runAgentEvents [--args='--scripted --show-model --show-hooks']"
    }
    val showModel = "--show-model" in args
    fun printHook(line: String) = println("│                  • $line")
    val onHook = if ("--show-hooks" in args) ::printHook else null
    suspend fun printEvents(model: Model) {
        val printer = AgentEventPrinter()
        val llm = if (showModel) model.trace { println("│                  ↳ ${it.traceLabel()}") } else model
        observeInventory(llm, onHook, printer::print)
    }
    if ("--scripted" in args) printEvents(scriptedInventory())
    else OpenAI(apiKey, baseUrl, providerId = providerId).use { client ->
        printEvents(client.responses(modelId))
    }
}

// Inherit Model.generate() so it collects this wrapper's stream exactly once.
internal fun Model.trace(onEvent: (ModelEvent) -> Unit): Model = object : Model {
    override val info = this@trace.info
    override fun prepare(request: ModelRequest) = this@trace.prepare(request)
    override fun stream(request: ModelRequest) = this@trace.stream(request).onEach { onEvent(it) }
}

/** Show the boundary and identifiers only. The public AgentEvent lines carry displayable data. */
internal fun ModelEvent.traceLabel(): String {
    val name = "ModelEvent.${javaClass.simpleName}"
    return when (this) {
        is ModelEvent.TextStart -> "$name blockId=$blockId"
        is ModelEvent.TextDelta -> "$name blockId=$blockId"
        is ModelEvent.TextEnd -> "$name blockId=$blockId"
        is ModelEvent.ReasoningStart -> "$name blockId=$blockId"
        is ModelEvent.ReasoningDelta -> "$name blockId=$blockId"
        is ModelEvent.ReasoningEnd -> "$name blockId=$blockId"
        is ModelEvent.ImageStart -> "$name blockId=$blockId"
        is ModelEvent.ImagePreview -> "$name blockId=$blockId"
        is ModelEvent.ImageEnd -> "$name blockId=$blockId"
        is ModelEvent.ToolCallStart -> "$name callId=$callId executor=$executor"
        is ModelEvent.ToolCallDelta -> "$name callId=$callId executor=$executor"
        is ModelEvent.ToolCallEnd -> "$name callId=${call.callId} executor=${call.executor}"
        is ModelEvent.ToolResult -> "$name callId=${result.callId}"
        is ModelEvent.End -> "$name finish=${response.finish}"
    }
}

internal suspend fun observeInventory(
    llm: Model,
    onHook: ((String) -> Unit)? = null,
    onEvent: (AgentEvent) -> Unit,
) {
    val key = SessionKey(SessionOwner("demo", "reader"), "inventory", "stock-demo")
    val store = InMemorySessionStore()
    // Two previous exchanges let the history hooks choose how much context to keep.
    store.append(
        key, 0, CommittedTurn(
            "previous", 1, UserMessage("门店几点营业？"),
            TurnOutput(AssistantMessage("上午九点。")),
        ),
    )
    store.append(
        key, 1, CommittedTurn(
            "product", 1, UserMessage("我想了解商品 K-21。"),
            TurnOutput(AssistantMessage("你需要查询 K-21 的库存吗？")),
        ),
    )

    val assistant = agent(AgentRuntime(store)) {
        id = key.agentId
        sessionScope { key.owner }
        model = llm
        instructions = "你是库存助手。先调用一次 get_stock 查询指定商品。收到结果后用一句中文回答，写出可售件数和是否够用。"
        limits { maxTurns = 3 }
        hooks {
            onExecution {
                before { it.events.progress("准备核对库存", completed = 0, total = 1) }
            }
            onTurn {
                before { it.dropHistory(4, reason = "new_lookup") }
            }
            onTurn {
                before { turn ->
                    // Both counts refer to the original four messages. Keep the last exchange for a follow-up.
                    if ("K-21" in turn.context.execution.input.text) {
                        turn.dropHistory(2, reason = "keep_product_context")
                    }
                    turn.addContext("可售库存已经扣除预留数量。", source = "inventory_policy")
                }
            }
            onModel {
                before { call ->
                    // Use extra effort for tool selection. The reply starts from the model default again.
                    val execution = call.context.execution
                    if (execution.turn == 1 && ReasoningEffort.High in execution.model.capabilities.reasoningEfforts) {
                        call.request = call.request.copy(reasoningEffort = ReasoningEffort.High)
                    }
                }
                after { hook -> onHook?.invoke("onModel.after  ${hook.response?.usage.describe()}") }
            }
            if (onHook != null) onTool {
                before { hook ->
                    onHook("onTool.before  name=${hook.call.name}  callId=${hook.call.callId}")
                }
                after { hook ->
                    onHook("onTool.after   name=${hook.call.name}  callId=${hook.call.callId}  status=${hook.status}")
                }
            }
        }
        tools {
            tool<StockQuery>("get_stock", "按商品编号 sku 查询可售库存") { query ->
                progress("正在查询 ${query.sku}")
                if (query.sku != "K-21") fail("没有该商品")
                val stock = buildJsonObject {
                    put("sku", query.sku)
                    put("available", 12)
                }
                events.emitCustom("inventory.checked", stock)
                events.progress("库存核对完成", completed = 1, total = 1)
                stock.toString()
            }
        }
    }

    assistant.use {
        // A second collection or run() would start a separate execution.
        val question = "商品 K-21 的可售库存够下单 5 件吗？"
        it.stream(question, sessionId = key.sessionId).collect { event ->
            onEvent(event)
            val payload = event.payload
            if (payload is ExecutionEnd) {
                check(payload.result is ExecutionResult.Completed) { "See ExecutionEnd for the failure details." }
            }
        }
    }
}
