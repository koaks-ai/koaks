package org.koaks.ai.providers

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.koaks.ai.*
import org.koaks.ai.providers.protocol.Protocol
import org.koaks.ai.providers.protocol.chat.ChatCompletions
import org.koaks.ai.providers.protocol.messages.Messages
import org.koaks.ai.providers.protocol.responses.Responses
import kotlin.test.*

internal val protocols = mapOf("chat" to ChatCompletions(), "responses" to Responses(), "messages" to Messages)

internal fun fixture(path: String) = checkNotNull(ProtocolContractTest::class.java.getResource("/$path")).readText()
internal fun frames(name: String, scenario: String) = fixture("$name/$scenario.frames").trimEnd().lines()

class ProtocolContractTest {
    private val request = ModelRequest(
        listOf(UserMessage("save")),
        instructions = "system",
        tools = listOf(ToolSchema("save", "save draft", """{"type":"object"}""")),
        maxOutputTokens = 60,
    )

    @Test
    fun reasoningEffortUsesTheProtocolFieldAndDoesNotChangeOtherRequestOptions() {
        val levels = mapOf(
            ReasoningEffort.None to "none",
            ReasoningEffort.Minimal to "minimal",
            ReasoningEffort.Low to "low",
            ReasoningEffort.Medium to "medium",
            ReasoningEffort.High to "high",
            ReasoningEffort.XHigh to "xhigh",
            ReasoningEffort.Max to "max",
        )
        for ((name, protocol) in protocols) {
            val original = Json.parseToJsonElement(fixture("$name/request.json")).jsonObject
            for ((effort, wire) in levels) {
                val configured = request.copy(reasoningEffort = effort)
                if (name == "messages" && wire in setOf("none", "minimal")) {
                    assertFailsWith<UnsupportedModelInputException> { protocol.encode("demo", configured, 60) }
                    continue
                }
                val field = when (name) {
                    "chat" -> "reasoning_effort" to JsonPrimitive(wire)
                    "responses" -> "reasoning" to JsonObject(mapOf("effort" to JsonPrimitive(wire)))
                    else -> "output_config" to JsonObject(mapOf("effort" to JsonPrimitive(wire)))
                }
                val actual = Json.parseToJsonElement(protocol.encode("demo", configured, 60))
                assertEquals(JsonObject(original + field), actual, "$name $effort")
            }
        }
    }

    private fun scripted(protocol: Protocol, frames: List<String>, onStart: () -> Unit = {}) =
        eventModel(ModelRef("local", "demo", protocol.id)) {
            onStart()
            val decoder = protocol.decoder(this)
            for (frame in frames) decoder.accept(frame)
            decoder.finish()
        }

    @Test
    fun threeProtocolsHaveTheSameVisibleContract() = runBlocking<Unit> {
        for ((name, protocol) in protocols) {
            val encoded = protocol.encode("demo", request, request.maxOutputTokens)
            assertEquals(Json.parseToJsonElement(fixture("$name/request.json")), Json.parseToJsonElement(encoded))
            for (scenario in listOf("save", "answer", "length", "invalid")) {
                var collections = 0
                val model = scripted(protocol, frames(name, scenario)) { collections++ }
                val events = model.stream(request).toList()
                val response = assertIs<ModelEvent.End>(events.last()).response
                assertEquals(1, events.count { it is ModelEvent.End })
                assertEquals(1, collections)
                val generated = model.generate(request)
                assertEquals(2, collections)
                assertEquals(response.message.blocks, generated.message.blocks)
                assertEquals(response.finish, generated.finish)
                assertEquals(response.usage, generated.usage)
                val usage = assertNotNull(response.usage)
                assertEquals(30L, usage.inputTokens)
                assertEquals(10L, usage.outputTokens)
                assertEquals(20L, usage.cacheReadInputTokens)
                if (name == "messages") assertEquals(2L, usage.cacheWriteInputTokens)
                else assertEquals(4L, usage.reasoningTokens)
                assertFalse("private-marker" in events.toString())
                assertFalse("private-marker" in response.toString())
                when (scenario) {
                    "answer" -> {
                        assertEquals("草稿已保存", response.message.text)
                        assertEquals(response.message.text, events.filterIsInstance<ModelEvent.TextEnd>().single().text)
                        assertEquals(FinishReason.Stop, response.finish)
                    }
                    "length" -> assertEquals(FinishReason.Length, response.finish)
                    else -> {
                        assertEquals(FinishReason.ToolCalls, response.finish)
                        val input = if (scenario == "invalid") null else """{"title":"Koaks"}"""
                        assertEquals(ToolCallBlock("c1", "save", input), response.message.blocks.single())
                        // Both tool fixtures produce one call followed by the terminal ModelEvent.End.
                        val updates = events.dropLast(1)
                        assertEquals(ModelEvent.ToolCallStart("c1", "save"), updates.first())
                        val deltas = updates.drop(1).dropLast(1)
                        assertTrue(deltas.isNotEmpty())
                        assertTrue(deltas.all {
                            it is ModelEvent.ToolCallDelta && it.callId == "c1" && it.executor == ToolExecutor.Local
                        })
                        val toolEnd = assertIs<ModelEvent.ToolCallEnd>(updates.last())
                        assertEquals(response.message.blocks.single(), toolEnd.call)
                    }
                }
            }
        }
    }

    @Test
    fun replayUsesTheCallIdAndOnlyTheOriginalProtocolGetsPrivateItems() = runBlocking<Unit> {
        for ((name, protocol) in protocols) {
            val first = scripted(protocol, frames(name, "save")).generate(request)
            val history = request.messages + first.message + ToolResultBlock("c1", "saved")
            val next = request.copy(messages = history)
            val body = Json.parseToJsonElement(protocol.encode("demo", next, 60)).jsonObject
            val result = body.getValue(if (name == "responses") "input" else "messages").jsonArray.last().jsonObject
            val id = when (name) {
                "chat" -> result.getValue("tool_call_id")
                "responses" -> result.getValue("call_id")
                else -> result.getValue("content").jsonArray.single().jsonObject.getValue("tool_use_id")
            }
            assertEquals(JsonPrimitive("c1"), id)
            assertEquals(name != "chat", "private-marker" in body.toString())
            if (name != "chat") {
                assertFailsWith<ModelProtocolException> { ChatCompletions().encode("demo", next, 60) }
            }
        }
    }

    @Test
    fun invalidTerminalFramesAndCallIdsNeverSucceed() = runBlocking<Unit> {
        for ((name, protocol) in protocols) {
            val data = frames(name, "save")
            for (bad in listOf(data.dropLast(1), data + data.last(), frames(name, "duplicate"), listOf("{bad"))) {
                assertFailsWith<ModelProtocolException> { scripted(protocol, bad).generate(request) }
            }
        }
    }

    @Test
    fun completeBlocksWithoutDeltasAndHostedToolsAreKept() = runBlocking<Unit> {
        val frames = listOf(
            """{"type":"message_start","message":{}}""",
            """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":"hello"}}""",
            """{"type":"content_block_stop","index":0}""",
            """{"type":"content_block_start","index":1,"content_block":{"type":"server_tool_use","id":"s","name":"web_search","input":{"q":"docs"}}}""",
            """{"type":"content_block_stop","index":1}""",
            """{"type":"content_block_start","index":2,"content_block":{"type":"web_search_tool_result","tool_use_id":"s","content":[{"title":"Docs","encrypted_content":"private-marker"}]}}""",
            """{"type":"content_block_stop","index":2}""",
            """{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""",
            """{"type":"message_stop"}""",
        )
        val seen = mutableListOf<ModelEvent.Content>()
        val response = scripted(Messages, frames).generate(request) { seen.add(it) }
        assertEquals(FinishReason.Stop, response.finish)
        assertEquals("hello", response.message.text)
        assertEquals(ToolExecutor.Provider, assertIs<ToolCallBlock>(response.message.blocks[1]).executor)
        assertEquals(ToolResultBlock("s", "Docs"), response.message.blocks.last())
        assertFalse("private-marker" in seen.toString())
        val replay = Messages.encode("demo", request.copy(messages = listOf(response.message)), 60)
        assertTrue("private-marker" in replay)
        assertNull(response.usage)
    }

    @Test
    fun messagesReplaysTextFromTheOpeningFrameAndFollowingDeltasOnce() = runBlocking<Unit> {
        val input = listOf(
            """{"type":"message_start","message":{}}""",
            """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":"first"}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":" second"}}""",
            """{"type":"content_block_stop","index":0}""",
            """{"type":"content_block_start","index":1,"content_block":{"type":"redacted_thinking","data":"private-marker"}}""",
            """{"type":"content_block_stop","index":1}""",
            """{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""",
            """{"type":"message_stop"}""",
        )
        val events = scripted(Messages, input).stream(request).toList()
        val message = assertIs<ModelEvent.End>(events.last()).response.message
        assertEquals("first second", message.text)
        assertEquals(message.text, events.filterIsInstance<ModelEvent.TextEnd>().single().text)
        assertFalse("private-marker" in events.toString())
        val replay = Messages.encode("demo", request.copy(messages = listOf(message)), 60)
        val assistant = Json.parseToJsonElement(replay).jsonObject.getValue("messages").jsonArray.single()
        val blocks = assistant.jsonObject.getValue("content").jsonArray
        assertEquals(JsonPrimitive(message.text), blocks.first().jsonObject["text"])
        assertEquals(JsonPrimitive("private-marker"), blocks.last().jsonObject["data"])
    }

    @Test
    fun unknownStopCodesRemainUnknownAndDoNotInvalidateExtraFields() = runBlocking<Unit> {
        val cases = mapOf("chat" to "length", "messages" to "max_tokens", "responses" to "max_output_tokens")
        for ((name, native) in cases) {
            val input = frames(name, "length").map { line ->
                line.replace(native, "future_limit").replaceFirst("{", """{"new_field":42,""")
            }
            val response = scripted(protocols.getValue(name), input).generate(request)
            assertEquals(FinishReason.Unknown, response.finish)
            assertEquals("future_limit", response.rawFinish)
        }
    }

    @Test
    fun responsesSkipsPrivateReasoningPartsBeforeTheAnswer() = runBlocking<Unit> {
        val reasoning = """{"type":"reasoning","id":"r","content":[{"type":"reasoning_text","text":"private-marker"}]}"""
        val answer = """{"type":"message","id":"m","content":[{"type":"output_text","text":"ok"}]}"""
        val input = listOf(
            """{"type":"response.output_item.added","output_index":0,"item":{"type":"reasoning","id":"r"}}""",
            """{"type":"response.content_part.added","output_index":0,"item_id":"r","content_index":0,"part":{"type":"reasoning_text","text":""}}""",
            """{"type":"response.reasoning_text.delta","output_index":0,"item_id":"r","content_index":0,"delta":"private-marker"}""",
            """{"type":"response.reasoning_text.done","output_index":0,"item_id":"r","content_index":0,"text":"private-marker"}""",
            """{"type":"response.output_item.done","output_index":0,"item":$reasoning}""",
            """{"type":"response.output_item.added","output_index":1,"item":{"type":"message","id":"m"}}""",
            """{"type":"response.content_part.added","output_index":1,"item_id":"m","content_index":0,"part":{"type":"output_text","text":""}}""",
            """{"type":"response.output_text.delta","output_index":1,"item_id":"m","content_index":0,"delta":"ok"}""",
            """{"type":"response.output_item.done","output_index":1,"item":$answer}""",
            """{"type":"response.completed","response":{"status":"completed","output":[$reasoning,$answer]}}""",
        )
        val events = scripted(Responses(), input).stream(request).toList()
        assertEquals(4, events.size)
        assertIs<ModelEvent.TextStart>(events[0])
        assertEquals("ok", assertIs<ModelEvent.TextDelta>(events[1]).text)
        assertEquals("ok", assertIs<ModelEvent.TextEnd>(events[2]).text)
        assertEquals(TextBlock("ok"), assertIs<ModelEvent.End>(events[3]).response.message.blocks.single())
        assertFalse("private-marker" in events.toString())
    }

    @Test
    fun lifecycleEventsAndPrivateReasoningAreNotVisible() = runBlocking<Unit> {
        val model = eventModel(ModelRef("local", "demo", "responses")) {
            val decoder = Responses().decoder(this)
            decoder.accept("""{"type":"response.created"}""")
            decoder.accept("""{"type":"response.future_notification"}""")
            decoder.accept(
                """{"response":{"status":"completed","output":[{
                    "id":"r","type":"reasoning","summary":[{"type":"summary_text","text":"short"}],
                    "content":[{"type":"reasoning_text","text":"private-marker"}]
                }]}}""",
                event = "response.completed",
            )
            decoder.finish()
        }
        val events = model.stream(request).toList()
        assertFalse("private-marker" in events.toString())
        val message = assertIs<ModelEvent.End>(events.last()).response.message
        assertEquals(ReasoningBlock("short"), message.blocks.single())
        assertEquals("", message.text)
    }

    @Test
    fun replayRetainsUnknownNativeFieldsAndAssembledToolArguments() = runBlocking<Unit> {
        for (name in listOf("messages", "responses")) {
            val protocol = protocols.getValue(name)
            val data = frames(name, "save").map { line ->
                line.replace(""""type":"thinking"""", """"type":"thinking","provider_id":"opaque-123"""")
                    .replace(""""type":"reasoning"""", """"type":"reasoning","provider_id":"opaque-123"""")
            }
            val events = scripted(protocol, data).stream(request).toList()
            assertFalse("opaque-123" in events.toString())
            val message = assertIs<ModelEvent.End>(events.last()).response.message
            val body = protocol.encode("demo", request.copy(messages = listOf(message)), 60)
            assertTrue("opaque-123" in body)
            assertTrue("private-marker" in body)
            assertTrue("Koaks" in body)
        }
    }

    @Test
    fun structuralErrorsDoNotExposeTheFrame() = runBlocking<Unit> {
        for ((name, protocol) in protocols) {
            val bad = when (name) {
                "chat" -> """{"choices":[{"index":0,"delta":{"content":{"secret":"sensitive"}}}]}"""
                "responses" -> """{"type":"response.output_item.added","output_index":0,"item":{"type":"sensitive"}}"""
                else -> """{"type":"content_block_start","index":0,"content_block":{"type":"sensitive"}}"""
            }
            val failure = assertFailsWith<ModelProtocolException> { scripted(protocol, listOf(bad)).generate(request) }
            assertFalse("sensitive" in failure.stackTraceToString())
        }
    }

    @Test
    fun contradictoryFinalFunctionItemsAreRejected() = runBlocking<Unit> {
        val data = frames("responses", "save")
        for ((before, after) in listOf("save" to "write", "c1" to "c2", "Koaks" to "Other")) {
            val inconsistent = data.dropLast(1) + data.last().replace(before, after)
            assertFailsWith<ModelProtocolException> { scripted(Responses(), inconsistent).generate(request) }
        }
        val final = data.last().replace(
            """"type":"function_call","status":"completed"""",
            """"type":"function_call","status":"incomplete"""",
        )
        assertNotEquals(data.last(), final)
        assertFailsWith<ModelProtocolException> {
            scripted(Responses(), data.dropLast(1) + final).generate(request)
        }
    }

    @Test
    fun nativeErrorsAndFiltersTakePrecedenceOverCompleteArguments() = runBlocking<Unit> {
        for ((name, protocol) in protocols) {
            val data = frames(name, "length")
            val filter = if (name == "messages") "refusal" else "content_filter"
            val filtered = data.map {
                it.replace("max_output_tokens", filter).replace("max_tokens", filter).replace("length", filter)
            }
            assertEquals(FinishReason.Filtered, scripted(protocol, filtered).generate(request).finish)
            val failed = data.dropLast(1) + """{"type":"error","error":{"message":"secret"}}"""
            val response = scripted(protocol, failed).generate(request)
            assertEquals(FinishReason.Error, response.finish)
            assertFalse("secret" in response.toString())
        }
    }
}
