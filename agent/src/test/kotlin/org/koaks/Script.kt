package org.koaks

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.koaks.ai.*
import org.koaks.framework.AgentEvent
import org.koaks.framework.Execution
import kotlin.test.assertIs

internal class Script(private val steps: List<ModelResponse>) : Model {
    override val ref = ModelRef("test", "script", "local")
    val requests = mutableListOf<ModelRequest>()

    override fun stream(request: ModelRequest): Flow<ModelEvent> = flow {
        requests += request
        val response = steps[requests.lastIndex]
        response.message.blocks.filterIsInstance<ToolCallBlock>().forEach {
            emit(ModelEvent.ToolInputStart(it.callId, it.name))
            emit(ModelEvent.ToolInputDelta(it.callId, it.input.orEmpty()))
            emit(ModelEvent.ToolInputEnd(it.callId))
            emit(ModelEvent.ToolCall(it))
        }
        emit(ModelEvent.End(response))
    }
}

internal fun calls(vararg calls: ToolCallBlock, usage: Usage? = Usage(2, 3)) =
    ModelResponse(AssistantMessage(calls.toList()), FinishReason.ToolCalls, usage)

internal fun answer(text: String = "final", usage: Usage? = Usage(5, 7)) =
    ModelResponse(AssistantMessage(text), FinishReason.Stop, usage)

internal fun List<AgentEvent>.result() = assertIs<Execution.End>(last().payload).result
