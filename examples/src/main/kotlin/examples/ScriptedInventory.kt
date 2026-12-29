package examples

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.koaks.ai.FinishReason
import org.koaks.ai.ImageBlock
import org.koaks.ai.MediaSource
import org.koaks.ai.Modality
import org.koaks.ai.ModelCapabilities
import org.koaks.ai.ModelEvent
import org.koaks.ai.ModelFinish
import org.koaks.ai.ModelLimits
import org.koaks.ai.ModelRef
import org.koaks.ai.ReasoningEffort
import org.koaks.ai.ToolCallBlock
import org.koaks.ai.ToolResultBlock
import org.koaks.ai.Usage
import org.koaks.ai.eventModel

// Offline fixture for providers that omit reasoning summaries or generated images.
// Only the model stream is scripted. The agent runs the same hooks, session and local tool.
internal fun scriptedInventory() = eventModel(
    ref = ModelRef("local", "scripted-inventory", "demo"),
    configure = {
        limits = ModelLimits(contextWindow = 8_192, maxOutputTokens = 1_024)
        capabilities = ModelCapabilities(
            input = setOf(Modality.Text),
            output = setOf(Modality.Text, Modality.Image),
            reasoningEfforts = setOf(ReasoningEffort.Low, ReasoningEffort.High),
        )
        reasoningEffort = ReasoningEffort.Low
    },
) { request ->
    val result = request.messages.last() as? ToolResultBlock
    if (result == null) {
        val summary = "按商品编号查询可售库存。"
        emit(ModelEvent.ReasoningStart("summary"))
        emit(ModelEvent.ReasoningDelta("summary", summary))
        endReasoning("summary")

        val fragments = listOf("{\"sku\":", "\"K-21\"}")
        val call = ToolCallBlock("c1", "get_stock", fragments.joinToString(""))
        emit(ModelEvent.ToolCallStart(call.callId, call.name, call.executor))
        for (part in fragments) emit(ModelEvent.ToolCallDelta(call.callId, part, call.executor))
        // For a provider that only returns a complete call, emit ToolCallEnd. eventModel supplies ToolCallStart.
        emit(ModelEvent.ToolCallEnd(call))
        ModelFinish(FinishReason.ToolCalls, Usage(80, 16))
    } else {
        check(result.callId == "c1" && !result.isError)
        val available = Json.parseToJsonElement(result.text).jsonObject.getValue("available")
        val parts = listOf("K-21 可售 $available 件，", "足够下单 5 件。")
        emit(ModelEvent.TextStart("answer"))
        for (part in parts) emit(ModelEvent.TextDelta("answer", part))
        endText("answer")

        // Example file references only. No image service or file transfer is involved.
        emit(ModelEvent.ImageStart("chart"))
        emit(ModelEvent.ImagePreview("chart", 0, ImageBlock(MediaSource.FileId("stock-preview"))))
        emit(ModelEvent.ImageEnd("chart", ImageBlock(MediaSource.FileId("stock-final"))))
        ModelFinish(FinishReason.Stop, Usage(110, 20))
    }
}
