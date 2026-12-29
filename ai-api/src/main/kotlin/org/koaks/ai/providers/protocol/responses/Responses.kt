package org.koaks.ai.providers.protocol.responses

import org.koaks.ai.*
import org.koaks.ai.providers.ImageGeneration
import org.koaks.ai.providers.protocol.*
import org.koaks.ai.providers.protocol.responses.ResponseEvent.*

internal class Responses(private val imageGeneration: ImageGeneration? = null) : Protocol {
    override val id = "responses"
    override val path = "responses"
    private companion object {
        val history = ContinuationKey<List<ResponseOutput>>()
        val audioTypes = setOf("audio/wav", "audio/mpeg", "audio/mp4", "audio/webm", "audio/ogg", "audio/pcm")
    }

    override fun encode(model: String, request: ModelRequest): String {
        val input = buildList {
            for (entry in request.messages) when (entry) {
                is UserMessage -> {
                    val text = entry.singleText
                    if (text != null) add(ResponseInput.Message(Role.User, text))
                    else add(ResponseInput.User(entry.blocks.map(::part)))
                }
                is ToolResultBlock -> add(ResponseInput.Result(entry.callId, entry.text))
                is AssistantMessage -> addAll(history.read(entry) ?: assistant(entry))
            }
        }
        val tools = buildList {
            for (tool in request.tools) add(ResponseTool.Function(tool.name, tool.description, tool.schema()))
            if (input.any { it is ResponseInput.User && it.content.any { part -> part is ResponsePart.Video } }) {
                add(ResponseTool.VideoRead())
            }
            imageGeneration?.let { add(ResponseTool.Image(it.model, it.format.name.lowercase(), it.partialImages)) }
        }
        val choice = if (imageGeneration?.force == true) ResponsesRequest.ImageChoice() else null
        val body = ResponsesRequest(
            model, request.instructions, input, tools.ifEmpty { null }, request.maxOutputTokens, choice,
            reasoning = request.reasoningEffort?.let { ResponsesRequest.Reasoning(it.name.lowercase()) },
        )
        return requestJson.encodeToString(body)
    }

    private fun part(block: InputBlock): ResponsePart = when (block) {
        is TextBlock -> ResponsePart.Text(block.text)
        is ImageBlock -> {
            block.checkFormat()
            when (val source = block.source) {
                is MediaSource.Inline -> ResponsePart.Image(url = source.dataUrl())
                is MediaSource.Url -> ResponsePart.Image(url = source.url)
                is MediaSource.FileId -> ResponsePart.Image(id = source.id)
            }
        }
        is FileBlock -> when (val source = block.source) {
            is MediaSource.Inline -> ResponsePart.File(block.uploadName(), source.dataUrl())
            is MediaSource.Url -> ResponsePart.File(url = source.url)
            is MediaSource.FileId -> ResponsePart.File(id = source.id)
        }
        is AudioBlock -> {
            val format = block.sampleRate?.let { ResponsePart.Pcm(it) }
            when (val source = block.source) {
                is MediaSource.Inline -> {
                    if (source.mediaType !in audioTypes) unsupported("Unsupported Responses audio format")
                    ResponsePart.Audio(url = source.dataUrl(), format = format)
                }
                is MediaSource.FileId -> ResponsePart.Audio(id = source.id, format = format)
                is MediaSource.Url -> unsupported("Responses audio requires inline data or an uploaded file id")
            }
        }
        is VideoBlock -> {
            val file = block.source as? MediaSource.FileId ?: unsupported("Video read requires an uploaded file id")
            ResponsePart.Video(file.id)
        }
    }

    private fun assistant(message: AssistantMessage): List<ResponseInput> = message.blocks.mapNotNull { block ->
        when (block) {
            is TextBlock -> ResponseInput.Message(Role.Assistant, block.text)
            is ImageBlock -> unsupported("Missing image generation history")
            is ToolCallBlock -> {
                expect(block.executor == ToolExecutor.Local, "Missing hosted tool history")
                ResponseInput.Call(block.callId, block.name, block.input ?: "{}")
            }
            is ToolResultBlock -> malformed("Missing hosted tool history")
            is ReasoningBlock -> null
        }
    }

    override fun decoder(sink: ModelEventSink): Decoder<*> =
        ResponsesDecoder(sink, history, imageGeneration?.format ?: ImageGeneration.Format.PNG)
}

private class ResponsesDecoder(
    sink: ModelEventSink,
    private val history: ContinuationKey<List<ResponseOutput>>,
    private val imageFormat: ImageGeneration.Format,
) : Decoder<ResponseEvent>(sink, ResponseEvent.serializer(), responsesJson) {
    private class TextPart(val stream: TextStream, var full: String? = null)

    private class Item(val index: Int, val initial: ResponseItem, val call: ToolStream?) {
        val imageId get() = "image-$index"
        val parts = mutableMapOf<Int, TextPart>()
        var arguments: String? = null
        var done: ResponseOutput? = null
    }

    private val items = mutableMapOf<Int, Item>()

    override suspend fun decode(frame: ResponseEvent) {
        when (frame) {
            is Added -> {
                expect(frame.index !in items, "Duplicate output item")
                start(frame.index, frame.output.item)
            }
            is Done -> close(items[frame.index] ?: start(frame.index, frame.output.item), frame.output)
            is Preview -> {
                val item = item(frame)
                expect(item.initial is ResponseItem.GeneratedImage, "Unexpected image preview")
                sink.emit(ModelEvent.ImagePreview(item.imageId, frame.index, image(frame.data, frame.format)))
            }
            is ContentStart -> {
                // DeepSeek also opens content parts on reasoning items. Only explicit summaries are visible.
                if (item(frame).initial !is ResponseItem.Reasoning) part(frame)
            }
            is TextDelta -> part(frame).stream.append(frame.delta)
            is TextDone -> part(frame).full = frame.text
            is RefusalDelta -> part(frame).stream.append(frame.delta)
            is RefusalDone -> part(frame).full = frame.refusal
            is SummaryStart -> part(frame, true)
            is SummaryDelta -> part(frame, true).stream.append(frame.delta)
            is SummaryDone -> part(frame, true).full = frame.text
            is ArgumentDelta -> checkNotNull(function(frame).call).append(frame.delta)
            is Arguments -> function(frame).arguments = frame.arguments
            is Completed -> complete(frame.response, ResponseStatus.Completed)
            is Incomplete -> complete(frame.response, ResponseStatus.Incomplete)
            is Failed -> complete(frame.response, ResponseStatus.Failed)
            Ignored -> Unit
        }
    }

    private fun image(base64: String, format: String?): ImageBlock {
        val type = format ?: imageFormat.name.lowercase()
        expect(ImageGeneration.Format.entries.any { it.name.equals(type, ignoreCase = true) }, "Invalid image format")
        return try {
            ImageBlock(MediaSource.Inline("image/" + type.lowercase(), base64))
        } catch (_: IllegalArgumentException) {
            malformed("Invalid image data")
        }
    }

    private fun item(frame: Located): Item {
        val item = items[frame.outputIndex] ?: malformed("Unknown response item")
        expect(item.done == null, "Output item already closed")
        frame.itemId?.let { expect(it == item.initial.id, "Changed output item id") }
        return item
    }

    private fun function(frame: Located): Item = item(frame).also {
        expect(it.initial is ResponseItem.Function, "Unexpected function arguments")
    }

    private suspend fun part(frame: Part, reasoning: Boolean = false): TextPart {
        val item = item(frame)
        val valid = if (reasoning) item.initial is ResponseItem.Reasoning else item.initial is ResponseItem.Message
        expect(valid, "Unexpected text item")
        return item.parts.getOrPut(frame.index.checkedIndex()) { TextPart(text(reasoning)) }
    }

    private suspend fun start(index: Int, data: ResponseItem): Item {
        index.checkedIndex()
        val call = when (data) {
            is ResponseItem.Function -> tool(data.callId, data.name)
            is ResponseItem.Hosted -> tool(data.id, data.toolName, ToolExecutor.Provider)
            is ResponseItem.VideoRead -> {
                expect(data.execution == "server", "Client video reads are not supported")
                tool(data.callId, "video_read", ToolExecutor.Provider)
            }
            is ResponseItem.VideoResult, is ResponseItem.GeneratedImage,
            is ResponseItem.Message, is ResponseItem.Reasoning -> null
        }
        val item = Item(index, data, call)
        items[index] = item
        if (data is ResponseItem.GeneratedImage) sink.emit(ModelEvent.ImageStart(item.imageId))
        return item
    }

    private suspend fun closeText(item: Item, parts: List<ResponseItem.Part>) {
        val reasoning = item.initial is ResponseItem.Reasoning
        for ((index, content) in parts.withIndex()) {
            expect(reasoning == (content is ResponseItem.Part.Summary), "Unexpected summary content")
            val part = item.parts.getOrPut(index) { TextPart(text(reasoning)) }
            part.full = content.text
        }
        for (part in item.parts.values) part.stream.end(part.full)
    }

    private suspend fun close(item: Item, output: ResponseOutput) {
        val data = output.item
        expect(item.done == null && item.initial::class == data::class, "Inconsistent output item")
        data.id?.let { expect(item.initial.id == it, "Changed output item id") }
        when (data) {
            is ResponseItem.Message -> closeText(item, data.content)
            is ResponseItem.Reasoning -> closeText(item, data.summary)
            is ResponseItem.GeneratedImage -> Unit // Publish only the confirmed final image.
            is ResponseItem.VideoRead -> {
                expect(data.execution == "server" && data.callId == item.call?.id, "Changed video read")
                checkNotNull(item.call).end("{}")
            }
            is ResponseItem.VideoResult -> {
                expect(data.execution == "server", "Unexpected video read result")
                expect((item.initial as ResponseItem.VideoResult).callId == data.callId, "Changed video result id")
                sink.emit(ModelEvent.ToolResult(ToolResultBlock(data.callId, data.status, data.status != "completed")))
            }
            is ResponseItem.Function -> {
                val call = checkNotNull(item.call)
                expect(call.id == data.callId && call.name == data.name, "Changed call identity")
                call.end(data.arguments ?: item.arguments)
            }
            is ResponseItem.Hosted -> {
                val status = data.status ?: malformed("Missing hosted tool status")
                val action = (data as? ResponseItem.WebSearch)?.action
                checkNotNull(item.call).end(action?.toString() ?: "{}")
                sink.emit(ModelEvent.ToolResult(ToolResultBlock(data.id, status, status != "completed")))
            }
        }
        item.done = output
    }

    private suspend fun complete(response: ResponseBody, status: ResponseStatus) {
        response.status?.let { expect(it == status, "Inconsistent response status") }
        for ((index, output) in response.output.orEmpty().withIndex()) {
            val data = output.item
            val item = items[index] ?: start(index, data)
            val previous = item.done?.item
            if (previous == null) {
                close(item, output)
            } else {
                expect(previous::class == data::class && previous.id == data.id, "Changed final item")
                if (data is ResponseItem.Function && previous is ResponseItem.Function) {
                    expect(data.callId == previous.callId && data.name == previous.name, "Changed final call identity")
                    expect(data.arguments == previous.arguments, "Changed final arguments")
                }
                if (data is ResponseItem.GeneratedImage && previous is ResponseItem.GeneratedImage) {
                    expect(previous.result == null || previous.result == data.result, "Changed final image")
                }
                if (data is ResponseItem.VideoRead && previous is ResponseItem.VideoRead) {
                    expect(data.execution == "server" && data.callId == previous.callId, "Changed final video read")
                }
                if (data is ResponseItem.VideoResult && previous is ResponseItem.VideoResult) {
                    expect(data.execution == "server" && data.callId == previous.callId, "Changed final video result")
                }
                item.done = output
            }
        }
        val reason = response.incompleteDetails?.reason
        val finish = when (status) {
            ResponseStatus.Completed -> {
                response.output?.let { expect(it.size == items.size, "Missing final output") }
                for (item in items.values) {
                    val done = item.done?.item ?: malformed("Unfinished output item")
                    if (done is ResponseItem.Function) {
                        done.status?.let { expect(it == "completed", "Unfinished function call") }
                    }
                    if (done is ResponseItem.GeneratedImage) {
                        expect(done.status == null || done.status == "completed", "Unfinished image generation")
                        val data = done.result ?: malformed("Missing generated image")
                        sink.emit(ModelEvent.ImageEnd(item.imageId, image(data, done.format)))
                    }
                }
                if (items.values.any { it.call?.executor == ToolExecutor.Local }) FinishReason.ToolCalls
                else FinishReason.Stop
            }
            ResponseStatus.Incomplete ->
                IncompleteReason.entries.firstOrNull { it.wire == reason }?.reason ?: FinishReason.Unknown
            ResponseStatus.Failed -> FinishReason.Error
        }
        val outputs = items.values.mapNotNull { it.done }
        val requiresReplay = outputs.any {
            val item = it.item
            item is ResponseItem.Hosted || item is ResponseItem.GeneratedImage ||
                item is ResponseItem.VideoRead || item is ResponseItem.VideoResult ||
                (item is ResponseItem.Reasoning && item.encryptedContent != null)
        }
        val continuation = if (requiresReplay) history.bind(outputs, required = true) else null
        terminal = ModelFinish(finish, response.usage?.totals(), reason ?: status.name.lowercase(), continuation)
    }
}
