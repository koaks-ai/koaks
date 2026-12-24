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
    fun perRequestEffortDoesNotMutateTheSharedModelDefault() = runBlocking<Unit> {
        for (name in protocols.keys) {
            TestServer { exchange, _ -> exchange.reply(frames(name, "answer")) }.use { server ->
                val openai = OpenAI("test-key", server.url, server.client)
                val anthropic = Anthropic("test-key", server.url, server.client)
                val model = when (name) {
                    "chat" -> openai.chatCompletions("demo", reasoningEffort = ReasoningEffort.High)
                    "responses" -> openai.responses("demo", reasoningEffort = ReasoningEffort.High)
                    else -> anthropic.messages("demo", reasoningEffort = ReasoningEffort.High)
                }
                model.generate(request)
                model.generate(request.copy(reasoningEffort = ReasoningEffort.Low))
                model.generate(request)
                val levels = server.requests.map { body ->
                    when (name) {
                        "chat" -> body["reasoning_effort"]
                        "responses" -> body.getValue("reasoning").jsonObject["effort"]
                        else -> body.getValue("output_config").jsonObject["effort"]
                    }
                }
                assertEquals(listOf("high", "low", "high").map { JsonPrimitive(it) }, levels)
            }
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
                assertFalse("test-key" in model.ref.toString())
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
            OpenAI(null, server.url, maxOutputTokens = 20).use { openai ->
                val model = openai.chatCompletions("demo")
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
