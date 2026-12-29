package org.koaks.ai.providers.protocol.chat

import org.koaks.ai.*
import org.koaks.ai.providers.protocol.*

internal class ChatCompletions(private val videoUrl: Boolean = false) : Protocol {
    override val id = "chat-completions"
    override val path = "chat/completions"
    private val history = ContinuationKey<Unit>()

    override fun encode(model: String, request: ModelRequest): String {
        val messages = buildList {
            request.instructions?.let { add(ChatMessage.Plain(Role.System, it)) }
            for (entry in request.messages) {
                val message = when (entry) {
                    is UserMessage -> entry.singleText?.let { ChatMessage.Plain(Role.User, it) }
                        ?: ChatMessage.User(entry.blocks.map(::part))
                    is ToolResultBlock -> ChatMessage.Plain(Role.Tool, entry.text, toolCallId = entry.callId)
                    is AssistantMessage -> assistant(entry)
                }
                add(message)
            }
        }
        val tools = request.tools.map { ChatTool(ChatTool.Function(it.name, it.description, it.schema())) }
        val body = ChatRequest(
            model, messages, tools.ifEmpty { null }, request.maxOutputTokens,
            reasoningEffort = request.reasoningEffort?.name?.lowercase(),
        )
        return requestJson.encodeToString(body)
    }

    private fun part(block: InputBlock): ChatPart = when (block) {
        is TextBlock -> ChatPart.Text(block.text)
        is ImageBlock -> {
            block.checkFormat()
            ChatPart.Image(link(block.source))
        }
        is FileBlock -> {
            val file = when (val source = block.source) {
                is MediaSource.FileId -> ChatPart.FileData(id = source.id)
                is MediaSource.Inline -> {
                    if (source.mediaType != "application/pdf") unsupported("Chat Completions requires a PDF")
                    ChatPart.FileData(block.uploadName(), source.dataUrl())
                }
                is MediaSource.Url -> unsupported("Chat Completions expects inline PDF data or a file id")
            }
            ChatPart.File(file)
        }
        is AudioBlock -> {
            val source = block.source as? MediaSource.Inline ?: unsupported("Chat audio must be inline")
            val format = when (source.mediaType) {
                "audio/wav" -> "wav"
                "audio/mpeg", "audio/mp3" -> "mp3"
                else -> unsupported("Chat audio must be WAV or MP3")
            }
            ChatPart.Audio(ChatPart.AudioData(source.base64, format))
        }
        is VideoBlock -> {
            if (!videoUrl) unsupported("Video requires a compatible endpoint with videoUrl enabled")
            ChatPart.Video(link(block.source))
        }
    }

    private fun link(source: MediaSource) = when (source) {
        is MediaSource.Url -> ChatPart.Link(source.url)
        is MediaSource.Inline -> ChatPart.Link(source.dataUrl())
        is MediaSource.FileId -> unsupported("Chat image and video inputs require a URL or inline data")
    }

    private fun assistant(message: AssistantMessage): ChatMessage {
        history.read(message)
        if (message.images.isNotEmpty()) unsupported("Chat cannot replay assistant images")
        val calls = message.blocks.filterIsInstance<ToolCallBlock>().map {
            expect(it.executor == ToolExecutor.Local, "Cannot replay hosted tool on this protocol")
            ChatCall(it.callId, ChatCall.Function(it.name, it.input ?: "{}"))
        }
        val content = message.text.takeIf { it.isNotEmpty() || calls.isEmpty() }
        return ChatMessage.Plain(Role.Assistant, content, calls.ifEmpty { null })
    }

    override fun decoder(sink: ModelEventSink): Decoder<*> = ChatDecoder(sink)
}

private class ChatDecoder(sink: ModelEventSink) : Decoder<ChatChunk>(sink, ChatChunk.serializer()) {
    private val tools = mutableMapOf<Int, ToolStream>()
    private var output: TextStream? = null
    private var reason: String? = null
    private var usage: Usage? = null

    override suspend fun decode(frame: ChatChunk) {
        frame.usage?.let { usage = it.totals() }
        if (frame.choices.isEmpty()) {
            expect(frame.usage != null, "Missing chat choice")
            return
        }
        val choice = frame.choices.singleOrNull() ?: malformed("Unexpected chat choice")
        expect(choice.index == 0 && reason == null, "Only one chat choice is supported")
        val content = choice.delta.content ?: choice.delta.refusal
        if (!content.isNullOrEmpty()) {
            val stream = output ?: text().also { output = it }
            stream.append(content)
        }
        for (part in choice.delta.toolCalls.orEmpty()) {
            val index = part.index.checkedIndex()
            expect(part.type == null || part.type == "function", "Unexpected tool type")
            val call = tools.getOrPut(index) {
                tool(part.id ?: malformed("Missing call id"), part.function.name ?: malformed("Missing tool name"))
            }
            part.id?.let { expect(it == call.id, "Changed tool id") }
            part.function.name?.let { expect(it == call.name, "Changed tool name") }
            part.function.arguments?.let { call.append(it) }
        }
        reason = choice.finishReason
        if (reason != null) {
            output?.end()
            for (call in tools.values) call.end()
        }
    }

    // A usage-only chunk can follow finish_reason. Only the wire terminator completes the stream.
    override fun done() {
        val raw = reason ?: malformed("Missing chat finish reason")
        val finish = ChatStop.entries.firstOrNull { it.wire == raw }?.reason ?: FinishReason.Unknown
        terminal = ModelFinish(finish, usage, raw)
    }
}
