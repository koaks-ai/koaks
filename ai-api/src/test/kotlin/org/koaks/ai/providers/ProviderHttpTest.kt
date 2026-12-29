package org.koaks.ai.providers

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.koaks.ai.*
import java.io.IOException
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*

class ProviderHttpTest {
    private val request = ModelRequest(
        listOf(UserMessage("save")),
        instructions = "system",
        tools = listOf(ToolSchema("save", "save draft", """{"type":"object"}""")),
        maxOutputTokens = 60,
    )

    @Test
    fun requestsCanOnlyNarrowTheModelLimitAcrossAllThreeProtocols() = runBlocking<Unit> {
        for (name in protocols.keys) {
            TestServer { exchange, _ -> exchange.reply(frames(name, "answer")) }.use { server ->
                val openai = OpenAI("test-key", server.url, server.client)
                val anthropic = Anthropic("test-key", server.url, server.client)
                val settings: ModelConfig.() -> Unit = {
                    limits = ModelLimits(contextWindow = 128_000, maxOutputTokens = 16_384)
                    reasoningEffort = ReasoningEffort.High
                }
                val model = when (name) {
                    "chat" -> openai.chatCompletions("demo", settings)
                    "responses" -> openai.responses("demo", settings)
                    else -> anthropic.messages("demo", settings)
                }
                val inherit = request.copy(maxOutputTokens = null)
                model.generate(inherit)
                model.generate(request.copy(reasoningEffort = ReasoningEffort.Low))
                model.generate(request.copy(maxOutputTokens = 20_000))
                model.generate(inherit)
                val levels = server.requests.map { body ->
                    when (name) {
                        "chat" -> body["reasoning_effort"]
                        "responses" -> body.getValue("reasoning").jsonObject["effort"]
                        else -> body.getValue("output_config").jsonObject["effort"]
                    }
                }
                assertEquals(listOf("high", "low", "high", "high").map { JsonPrimitive(it) }, levels)
                val field = when (name) {
                    "chat" -> "max_completion_tokens"
                    "responses" -> "max_output_tokens"
                    else -> "max_tokens"
                }
                val expected = listOf(16_384, 60, 16_384, 16_384)
                assertEquals(expected.map { JsonPrimitive(it) }, server.requests.map { it[field] })
            }
        }
    }

    @Test
    fun aSharedClientKeepsModelsIndependentAndUsesTheHostProviderId() = runBlocking<Unit> {
        TestServer { exchange, _ -> exchange.reply(frames("responses", "answer")) }.use { server ->
            val client = OpenAI("private-key", server.url, server.client, providerId = "my-gateway")
            val first = client.responses("small") { limits = ModelLimits(maxOutputTokens = 20) }
            val second = client.responses("large")
            assertEquals(ModelRef("my-gateway", "small", "responses"), first.info.ref)
            assertEquals(ModelRef("my-gateway", "large", "responses"), second.info.ref)
            assertNull(second.info.limits.maxOutputTokens)
            assertFalse("private-key" in first.info.toString())
            assertFalse(server.url in first.info.toString())
            val inherit = request.copy(maxOutputTokens = null)
            first.generate(inherit)
            second.generate(inherit)
            assertEquals(JsonPrimitive(20), server.requests.first()["max_output_tokens"])
            assertFalse("max_output_tokens" in server.requests.last())
        }
    }

    @Test
    fun chatOmitsTheOutputFieldWhenBothLimitsAreUnknown() = runBlocking<Unit> {
        TestServer { exchange, _ -> exchange.reply(frames("chat", "answer")) }.use { server ->
            val model = OpenAI(null, server.url, server.client).chatCompletions("demo")
            model.generate(request.copy(maxOutputTokens = null))
            assertFalse("max_completion_tokens" in server.requests.single())
        }
    }

    @Test
    fun messagesRequiresAnEffectiveLimitBeforeSending() = runBlocking<Unit> {
        TestServer { exchange, _ -> exchange.reply(frames("messages", "answer")) }.use { server ->
            val client = Anthropic("test-key", server.url, server.client, providerId = "claude-proxy")
            val model = client.messages("demo")
            val inherit = request.copy(maxOutputTokens = null)
            assertEquals("claude-proxy", model.info.ref.provider)
            assertNull(model.info.limits.maxOutputTokens)
            assertNull(model.prepare(inherit).maxOutputTokens)
            val error = assertFailsWith<UnsupportedModelInputException> { model.generate(inherit) }
            assertTrue("max_tokens" in error.message.orEmpty())
            assertTrue(server.requests.isEmpty())
            model.generate(request.copy(maxOutputTokens = 8192))
            assertEquals(JsonPrimitive(8192), server.requests.single()["max_tokens"])
        }
    }

    @Test
    fun realHttpRequestsMatchTheProtocolFixtures() = runBlocking<Unit> {
        for ((name, protocol) in protocols) {
            TestServer { exchange, _ -> exchange.reply(frames(name, "answer")) }.use { server ->
                val model = server.model(name)
                assertEquals("草稿已保存", model.generate(request).message.text)
                assertEquals("/v1/" + protocol.path, server.paths.single())
                assertEquals(Json.parseToJsonElement(fixture("$name/request.json")), server.requests.single())
                val headers = server.headers.single()
                assertEquals("text/event-stream", headers["Accept"]?.single())
                if (name == "messages") {
                    assertEquals("test-key", headers["x-api-key"]?.single())
                    assertEquals("2023-06-01", headers["anthropic-version"]?.single())
                } else assertEquals("Bearer test-key", headers["Authorization"]?.single())
                assertFalse("test-key" in model.info.toString())
            }
        }
    }

    @Test
    fun statusFailuresAreRedactedAndDisconnectsNeverRetry() = runBlocking<Unit> {
        TestServer { exchange, n ->
            when (n) {
                0 -> {
                    exchange.sendResponseHeaders(401, 0)
                    exchange.responseBody.write("test-key secret".toByteArray())
                }
                1 -> exchange.reply(frames("chat", "save").dropLast(1))
                else -> exchange.reply(frames("chat", "answer"))
            }
        }.use { server ->
            val model = server.model("chat")
            val failure = assertFailsWith<IOException> { model.generate(request) }
            assertTrue("401" in failure.toString())
            assertFalse("test-key" in failure.toString())
            assertFailsWith<ModelProtocolException> { model.generate(request) }
            val downstream = IllegalArgumentException("collector")
            assertSame(downstream, assertFailsWith<IllegalArgumentException> {
                model.stream(request).collect { throw downstream }
            })
            assertEquals(3, server.requests.size)
        }
    }

    @Test
    fun streamingAndCancellationAreIsolatedBeforeHeadersAndDuringBody() = runBlocking<Unit> {
        for (beforeHeaders in listOf(true, false)) {
            val started = CompletableDeferred<Unit>()
            val firstDelta = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            TestServer { exchange, n ->
                if (n == 0) {
                    started.complete(Unit)
                    if (!beforeHeaders) {
                        exchange.openStream()
                        exchange.frame(frames("chat", "answer")[1])
                    }
                    release.await(8, TimeUnit.SECONDS)
                } else exchange.reply(frames("chat", "answer"))
            }.use { server ->
                try {
                    withTimeout(5_000) {
                        val model = server.model("chat")
                        val job = launch {
                            model.generate(request) { if (it is ModelEvent.TextDelta) firstDelta.complete(Unit) }
                        }
                        started.await()
                        if (!beforeHeaders) firstDelta.await()
                        assertEquals("草稿已保存", model.generate(request).message.text)
                        job.cancelAndJoin()
                        assertTrue(job.isCancelled)
                        OpenAI(null, server.url, server.client).close()
                        assertEquals("草稿已保存", model.generate(request).message.text)
                        assertEquals(3, server.requests.size)
                    }
                } finally {
                    release.countDown()
                }
            }
        }
    }

    @Test
    fun suspendedCollectorAppliesBackpressureAndDoesNotHoldUpAnotherRequest() = runBlocking<Unit> {
        val paused = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        TestServer { exchange, _ -> exchange.reply(frames("chat", "answer")) }.use { server ->
            OpenAI(null, server.url).use { openai ->
                val model = openai.chatCompletions("demo") { limits = ModelLimits(maxOutputTokens = 20) }
                withTimeout(5_000) {
                    val first = async {
                        model.generate(request) {
                            if (it is ModelEvent.TextDelta) {
                                paused.complete(Unit)
                                release.await()
                            }
                        }
                    }
                    paused.await()
                    assertEquals("草稿已保存", model.generate(request).message.text)
                    assertFalse(first.isCompleted)
                    release.complete(Unit)
                    assertEquals("草稿已保存", first.await().message.text)
                }
                assertTrue(server.headers.all { it["Authorization"] == null })
                assertTrue(server.requests.all { it["max_completion_tokens"] == JsonPrimitive(20) })
            }
        }
    }

    @Test
    fun idleStreamTimesOut() = runBlocking<Unit> {
        val release = CountDownLatch(1)
        TestServer { exchange, _ ->
            exchange.openStream()
            exchange.frame(frames("chat", "answer")[1])
            release.await(5, TimeUnit.SECONDS)
        }.use { server ->
            try {
                withTimeout(3_000) {
                    val model = server.model("chat", Duration.ofMillis(400))
                    assertFailsWith<HttpTimeoutException> { model.generate(request) }
                }
            } finally {
                release.countDown()
            }
        }
    }
}
