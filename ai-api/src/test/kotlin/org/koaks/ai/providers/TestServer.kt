package org.koaks.ai.providers

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.koaks.ai.Model
import org.koaks.ai.ModelLimits
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

internal class TestServer(private val respond: (HttpExchange, Int) -> Unit) : AutoCloseable {
    private val workers = Executors.newVirtualThreadPerTaskExecutor()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val requests = CopyOnWriteArrayList<JsonObject>()
    val paths = CopyOnWriteArrayList<String>()
    val headers = CopyOnWriteArrayList<Map<String, List<String>>>()
    val url = "http://127.0.0.1:${server.address.port}/v1"
    val client: HttpClient = HttpClient.newHttpClient()

    init {
        server.executor = workers
        server.createContext("/") { exchange ->
            exchange.use {
                val body = Json.parseToJsonElement(it.requestBody.bufferedReader().readText()).jsonObject
                val index = synchronized(requests) {
                    paths.add(it.requestURI.path)
                    headers.add(it.requestHeaders)
                    requests.add(body)
                    requests.lastIndex
                }
                respond(it, index)
            }
        }
        server.start()
    }

    fun model(name: String, timeout: Duration = Duration.ofSeconds(5)): Model {
        val openai = OpenAI("test-key", url, client, timeout)
        val cap = ModelLimits(maxOutputTokens = 90)
        return when (name) {
            "chat" -> openai.chatCompletions("demo") { limits = cap }
            "responses" -> openai.responses("demo") { limits = cap }
            "messages" -> Anthropic("test-key", url, client, timeout).messages("demo") { limits = cap }
            else -> error("Unknown protocol")
        }
    }

    override fun close() {
        server.stop(0)
        workers.shutdownNow()
        client.shutdownNow()
    }
}

internal fun HttpExchange.openStream() {
    responseHeaders.add("Content-Type", "text/event-stream")
    sendResponseHeaders(200, 0)
}

internal fun HttpExchange.frame(data: String) {
    responseBody.write("data: $data\r\n\r\n".toByteArray())
    responseBody.flush()
}

internal fun HttpExchange.reply(data: List<String>) {
    openStream()
    data.forEach { frame(it) }
}
