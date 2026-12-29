package examples

import kotlinx.coroutines.runBlocking
import org.koaks.ai.Modality
import org.koaks.ai.Model
import org.koaks.ai.ModelRequest
import org.koaks.ai.ReasoningEffort
import org.koaks.ai.Usage
import org.koaks.ai.UserMessage
import org.koaks.framework.AgentEvent
import org.koaks.framework.ContextTrimmed
import org.koaks.framework.ExecutionEnd
import org.koaks.framework.ExecutionRef
import org.koaks.framework.ExecutionResult
import org.koaks.framework.ModelEnd
import org.koaks.framework.ModelStatus
import org.koaks.framework.TextDelta
import org.koaks.framework.ToolInputDelta
import org.koaks.framework.ToolInputEnd
import org.koaks.framework.ToolInputStart
import org.koaks.framework.ToolStart
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AgentEventsTest {
    @Test
    fun hooksReadUsagePerResponseAndIdentifyTheSameToolCall() = runBlocking<Unit> {
        val hooks = mutableListOf<String>()
        observeInventory(scriptedInventory(), onHook = { hooks += it }) {}
        assertEquals(
            listOf(
                "onModel.after  tokens  in=80  out=16",
                "onTool.before  name=get_stock  callId=c1",
                "onTool.after   name=get_stock  callId=c1  status=Completed",
                "onModel.after  tokens  in=110  out=20",
            ),
            hooks,
        )
    }

    @Test
    fun inventoryOverridesEffortOnlyWhileChoosingTheTool() = runBlocking<Unit> {
        val script = scriptedInventory()
        val efforts = mutableListOf<ReasoningEffort?>()
        val model = object : Model {
            override val info = script.info
            override fun prepare(request: ModelRequest) = script.prepare(request)
            override fun stream(request: ModelRequest) = script.stream(request).also {
                efforts += request.reasoningEffort
            }
        }
        observeInventory(model) {}
        assertEquals(listOf<ReasoningEffort?>(ReasoningEffort.High, ReasoningEffort.Low), efforts)
    }

    @Test
    fun tracingKeepsModelLimitsAndDefaultEffort() {
        val model = scriptedInventory().trace { error("Preparing a request must not start a stream") }
        assertEquals(8_192, model.info.limits.contextWindow)
        assertEquals(1_024, model.info.limits.maxOutputTokens)
        assertTrue(Modality.Image in model.info.capabilities.output)
        val request = model.prepare(ModelRequest(listOf(UserMessage("check stock"))))
        assertEquals(model.info.limits.maxOutputTokens, request.maxOutputTokens)
        assertEquals(ReasoningEffort.Low, request.reasoningEffort)
    }

    @Test
    fun tracingReportsModelBoundariesInsideTheOriginalExecution() = runBlocking<Unit> {
        val trace = mutableListOf<String>()
        val model = scriptedInventory().trace { trace += it.traceLabel() }
        observeInventory(model) {
            when (val payload = it.payload) {
                is ToolInputStart, is ToolInputDelta, is ToolInputEnd, is ToolStart -> trace += payload.javaClass.simpleName
                else -> Unit
            }
        }
        assertEquals(
            listOf(
                "ModelEvent.ReasoningStart blockId=summary",
                "ModelEvent.ReasoningDelta blockId=summary",
                "ModelEvent.ReasoningEnd blockId=summary",
                "ModelEvent.ToolCallStart callId=c1 executor=Local",
                "ToolInputStart",
                "ModelEvent.ToolCallDelta callId=c1 executor=Local",
                "ToolInputDelta",
                "ModelEvent.ToolCallDelta callId=c1 executor=Local",
                "ToolInputDelta",
                "ModelEvent.ToolCallEnd callId=c1 executor=Local",
                "ToolInputEnd",
                "ModelEvent.End finish=ToolCalls",
                "ToolStart",
                "ModelEvent.TextStart blockId=answer",
                "ModelEvent.TextDelta blockId=answer",
                "ModelEvent.TextDelta blockId=answer",
                "ModelEvent.TextEnd blockId=answer",
                "ModelEvent.ImageStart blockId=chart",
                "ModelEvent.ImagePreview blockId=chart",
                "ModelEvent.ImageEnd blockId=chart",
                "ModelEvent.End finish=Stop",
            ),
            trace,
        )
    }

    @Test
    fun printsAllEventTypesInDeliveryOrder() = runBlocking<Unit> {
        val events = mutableListOf<AgentEvent>()
        observeInventory(scriptedInventory()) { events += it }
        val lines = events.map { it.formatEvent(42) }
        val rows = lines.flatMap { it.lines() }.filter { it.startsWith("│  0") }
        val names = rows.map { it.substringAfter("ms ").trim().split(Regex("\\s+"), limit = 3)[1] }
        assertEquals(25, names.distinct().size)
        assertEquals(events.map { it.payload.javaClass.simpleName }, names)
        assertEquals((1L..events.size.toLong()).toList(), events.map { it.seq })
        assertEquals(
            listOf(
                "ExecutionStart", "ExecutionProgress", "TurnStart", "ContextInjected", "ContextInjected",
                "ContextTrimmed", "ModelStart", "ReasoningStart", "ReasoningDelta", "ReasoningEnd",
                "ToolInputStart", "ToolInputDelta", "ToolInputDelta", "ToolInputEnd", "ModelEnd",
                "ToolStart", "ToolProgress", "Custom", "ExecutionProgress", "ToolEnd", "TurnEnd",
                "TurnStart", "ContextInjected", "ContextInjected", "ContextTrimmed", "ModelStart",
                "TextStart", "TextDelta", "TextDelta", "TextEnd", "ImageStart", "ImagePreview",
                "ImageEnd", "ModelEnd", "TurnEnd", "ExecutionEnd",
            ),
            names,
        )
        assertEquals(
            listOf(ContextTrimmed(2, 3, "keep_product_context"), ContextTrimmed(2, 5, "keep_product_context")),
            events.map { it.payload }.filterIsInstance<ContextTrimmed>(),
        )
        val fragments = events.map { it.payload }.filterIsInstance<ToolInputDelta>()
        assertEquals("""{"sku":"K-21"}""", fragments.joinToString("") { it.delta })
        assertTrue(lines.any { "ToolInputDelta" in it && "K-21" in it })
        assertTrue(lines.any { "inventory.checked" in it && "available" in it })
        val end = assertIs<ExecutionEnd>(events.last().payload)
        val result = assertIs<ExecutionResult.Completed>(end.result)
        assertEquals(2, result.completedTurns)
        assertTrue(result.text in lines.last() && "stock-final" in lines.last())
    }

    @Test
    fun escapesMultilineDeltasAndShowsTokenDetails() {
        val ref = ExecutionRef("weather", "demo")
        val delta = AgentEvent(ref, 5, 1, TextDelta("b", "杭州\n晴")).formatEvent(123)
        assertEquals(1, delta.lines().size)
        assertTrue("杭州\\n晴" in delta && "005" in delta && "123 ms" in delta && "T1" in delta)
        val usage = Usage(21, 9, 10, 2, 5)
        val end = AgentEvent(ref, 6, 1, ModelEnd(ModelStatus.Completed, usage = usage)).formatEvent(124)
        assertTrue("in=21  out=9  cacheRead=10  cacheWrite=2  reasoning=5" in end)
    }
}
