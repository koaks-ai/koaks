package org.koaks.ai.providers.protocol.messages

import kotlinx.serialization.json.JsonObject
import org.koaks.ai.*
import org.koaks.ai.providers.protocol.*

internal object Messages : Protocol {
    override val id = "messages"
    override val path = "messages"
    private val history = ContinuationKey<List<BlockPayload>>()

    override fun encode(model: String, request: ModelRequest): String {
        val maxTokens = request.maxOutputTokens
            ?: unsupported("Messages requires max_tokens. Set ModelLimits.maxOutputTokens or ModelRequest.maxOutputTokens.")
        val outputConfig = when (val effort = request.reasoningEffort) {
            null -> null
            ReasoningEffort.None, ReasoningEffort.Minimal ->
                unsupported("Messages effort must be low, medium, high, xhigh or max")
            else -> MessagesRequest.OutputConfig(effort.name.lowercase())
        }
        val messages = buildList {
            val pending = mutableListOf<BlockPayload>()
            fun flushResults() {
                if (pending.isEmpty()) return
                add(ClaudeMessage.Blocks(Role.User, pending.toList()))
                pending.clear()
            }
            for (entry in request.messages) {
                if (entry !is ToolResultBlock) flushResults()
                when (entry) {
                    is UserMessage -> {
                        val text = entry.singleText
                        if (text != null) add(ClaudeMessage.User(text))
                        else add(ClaudeMessage.Blocks(Role.User, entry.blocks.map(::input)))
                    }
                    is AssistantMessage -> add(ClaudeMessage.Blocks(Role.Assistant, history.read(entry) ?: content(entry)))
                    is ToolResultBlock -> {
                        val result = ClaudeBlock.Result(entry.callId, entry.text, entry.isError)
                        pending.add(BlockPayload(result))
                    }
                }
            }
            flushResults()
        }
        val tools = request.tools.map { MessagesRequest.Tool(it.name, it.description, it.schema()) }
        val body = MessagesRequest(
            model, messages, request.instructions, maxTokens, tools.ifEmpty { null },
            outputConfig = outputConfig,
        )
        return requestJson.encodeToString(body)
    }

    private fun input(block: InputBlock): BlockPayload {
        val value = when (block) {
            is TextBlock -> ClaudeBlock.Text(block.text)
            is ImageBlock -> {
                block.checkFormat()
                ClaudeBlock.Image(source(block.source, image = true))
            }
            is FileBlock -> ClaudeBlock.Document(source(block.source, image = false), block.filename)
            is AudioBlock, is VideoBlock -> unsupported("Messages does not accept audio or video blocks")
        }
        return BlockPayload(value)
    }

    private fun source(source: MediaSource, image: Boolean): ClaudeSource = when (source) {
        is MediaSource.FileId -> ClaudeSource.File(source.id)
        is MediaSource.Url -> ClaudeSource.Url(source.url)
        is MediaSource.Inline -> when {
            image || source.mediaType == "application/pdf" -> ClaudeSource.Inline(source.mediaType, source.base64)
            source.mediaType == "text/plain" -> {
                val text = try {
                    source.bytes().decodeToString(throwOnInvalidSequence = true)
                } catch (_: java.nio.charset.CharacterCodingException) {
                    unsupported("Plain text documents must use UTF-8")
                }
                ClaudeSource.Text(text)
            }
            else -> unsupported("Messages documents must be PDF or plain text")
        }
    }

    private fun content(message: AssistantMessage) = message.blocks.mapNotNull { block ->
        when (block) {
            is TextBlock -> BlockPayload(ClaudeBlock.Text(block.text))
            is ImageBlock -> unsupported("Messages cannot replay assistant images")
            is ToolCallBlock -> {
                expect(block.executor == ToolExecutor.Local, "Missing hosted tool history")
                val input = block.input?.let(::parseObject) ?: JsonObject(emptyMap())
                BlockPayload(ClaudeBlock.Local(block.callId, block.name, input))
            }
            is ToolResultBlock -> malformed("Missing hosted tool history")
            is ReasoningBlock -> null
        }
    }

    override fun decoder(sink: ModelEventSink): Decoder<*> = MessagesDecoder(sink, history)
}

private class MessagesDecoder(
    sink: ModelEventSink,
    private val history: ContinuationKey<List<BlockPayload>>,
) : Decoder<MessageEvent>(sink, MessageEvent.serializer(), messagesJson) {
    private class Block(val initial: BlockPayload) {
        var text: TextStream? = null
        var tool: ToolStream? = null
        // Signed thinking is private protocol state used only for replay.
        val thinking = StringBuilder()
        val signature = StringBuilder()
        var complete: BlockPayload? = null
    }

    private val blocks = mutableMapOf<Int, Block>()
    private var started = false
    private var reason: String? = null
    private var usage = MessageUsage()

    override suspend fun decode(frame: MessageEvent) {
        if (frame == MessageEvent.Ignored) return
        if (frame is MessageEvent.Start) {
            expect(!started, "Duplicate message start")
            started = true
            frame.message.usage?.let { usage = it }
            return
        }
        expect(started, "Missing message start")
        when (frame) {
            is MessageEvent.BlockStart -> start(frame.index.checkedIndex(), frame.block)
            is MessageEvent.Delta -> delta(open(frame.index), frame.delta)
            is MessageEvent.BlockStop -> close(open(frame.index))
            is MessageEvent.Update -> {
                frame.usage?.let { usage = usage.update(it) }
                frame.delta?.stopReason?.let {
                    expect(reason == null, "Duplicate stop reason")
                    reason = it
                }
            }
            MessageEvent.Stop -> finishMessage()
            else -> Unit
        }
    }

    private fun open(index: Int): Block {
        val block = blocks[index] ?: malformed("Unknown content block")
        expect(block.complete == null, "Block already closed")
        return block
    }

    private suspend fun start(index: Int, payload: BlockPayload) {
        expect(index !in blocks && reason == null, "Unexpected content block")
        val block = Block(payload)
        blocks[index] = block
        when (val data = payload.value) {
            is ClaudeBlock.Text -> {
                val stream = text()
                block.text = stream
                if (data.text.isNotEmpty()) stream.append(data.text)
            }
            is ClaudeBlock.Thinking -> {
                block.thinking.append(data.thinking)
                block.signature.append(data.signature)
            }
            is ClaudeBlock.Redacted -> Unit
            is ClaudeBlock.Call -> {
                val executor = if (data is ClaudeBlock.Local) ToolExecutor.Local else ToolExecutor.Provider
                block.tool = tool(data.id, data.name, executor)
            }
            is ClaudeBlock.HostedResult -> sink.emit(ModelEvent.ToolResult(data.visible()))
            is ClaudeBlock.Result, is ClaudeBlock.Image, is ClaudeBlock.Document ->
                malformed("Unexpected input block in model output")
        }
    }

    private suspend fun delta(block: Block, delta: BlockDelta) {
        when (delta) {
            is BlockDelta.Text -> block.text?.append(delta.text) ?: malformed("Unexpected text delta")
            is BlockDelta.Thinking -> {
                expect(block.initial.value is ClaudeBlock.Thinking, "Unexpected thinking delta")
                block.thinking.append(delta.thinking)
            }
            is BlockDelta.Signature -> {
                expect(block.initial.value is ClaudeBlock.Thinking, "Unexpected signature delta")
                block.signature.append(delta.signature)
            }
            is BlockDelta.Input -> block.tool?.append(delta.fragment) ?: malformed("Unexpected tool delta")
            BlockDelta.Citation -> Unit
        }
    }

    private suspend fun close(block: Block) {
        val completed = when (val data = block.initial.value) {
            is ClaudeBlock.Text -> ClaudeBlock.Text(checkNotNull(block.text).end())
            is ClaudeBlock.Thinking -> {
                expect(block.signature.isNotEmpty(), "Missing thinking signature")
                ClaudeBlock.Thinking(block.thinking.toString(), block.signature.toString())
            }
            is ClaudeBlock.Call -> {
                val call = checkNotNull(block.tool)
                val full = if (call.hasArguments) null else data.input?.toString()
                val input = call.end(full) ?: JsonObject(emptyMap())
                when (data) {
                    is ClaudeBlock.Local -> data.copy(input = input)
                    is ClaudeBlock.Hosted -> data.copy(input = input)
                }
            }
            else -> data
        }
        block.complete = block.initial.withValue(completed)
    }

    private fun finishMessage() {
        val raw = reason ?: malformed("Missing message stop reason")
        val finish = MessageStop.entries.firstOrNull { it.wire == raw }?.reason ?: FinishReason.Unknown
        val items = blocks.values.mapNotNull { it.complete }
        if (finish == FinishReason.Stop || finish == FinishReason.ToolCalls) {
            expect(items.size == blocks.size, "Unclosed message block")
        }
        val needsReplay = items.any { it.value !is ClaudeBlock.Text && it.value !is ClaudeBlock.Local }
        val continuation = if (needsReplay) history.bind(items, required = true) else null
        terminal = ModelFinish(finish, usage.totals(), raw, continuation)
    }
}
