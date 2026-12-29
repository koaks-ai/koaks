package org.koaks.ai.providers

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.koaks.ai.*
import org.koaks.core.agent
import org.koaks.core.run
import org.koaks.core.stream
import org.koaks.framework.*
import org.koaks.runtime.SessionOwner
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlin.test.*

class ResponsesMediaTest {
    private val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
    private val snapshot = """{"type":"image_generation_call","id":"ig-private","status":"completed","result":"$png"}"""
    private val caption = """{"type":"message","id":"m1","content":[{"type":"output_text","text":"done"}]}"""
    private val generated = listOf(
        """{"type":"response.output_item.added","output_index":0,"item":{"type":"image_generation_call","id":"ig-private","status":"in_progress"}}""",
        """{"type":"response.image_generation_call.partial_image","output_index":0,"item_id":"ig-private","partial_image_index":0,"partial_image_b64":"AQID"}""",
        """{"type":"response.output_item.done","output_index":1,"item":$caption}""",
        """{"type":"response.output_item.done","output_index":0,"item":$snapshot}""",
        """{"type":"response.completed","response":{"status":"completed","output":[$snapshot,$caption]}}""",
    )

    @Test
    fun generatedImageHasOneFinalValueAndKeepsItsPosition() = runBlocking<Unit> {
        TestServer { exchange, _ -> exchange.reply(generated) }.use { server ->
            OpenAI("test", server.url, server.client).use { provider ->
                val config = ImageGeneration(model = "art", partialImages = 1, force = true)
                val model = provider.responses("demo") { imageGeneration = config }
                val events = model.stream(ModelRequest(listOf(UserMessage("draw")))).toList()
                val request = server.requests.single()
                assertEquals(
                    Json.parseToJsonElement("""[{"type":"image_generation","model":"art","output_format":"png","partial_images":1}]"""),
                    request["tools"],
                )
                assertEquals(Json.parseToJsonElement("""{"type":"image_generation"}"""), request["tool_choice"])
                assertEquals(1, events.filterIsInstance<ModelEvent.ImagePreview>().size)
                val image = events.filterIsInstance<ModelEvent.ImageEnd>().single().image
                val response = assertIs<ModelEvent.End>(events.last()).response
                assertEquals(listOf(image, TextBlock("done")), response.message.blocks)
                assertEquals("done", response.message.text)
                assertEquals(1, ImageIO.read(ByteArrayInputStream(image.bytes())).width)
                assertFalse("ig-private" in events.toString())
                assertFalse(png in events.toString())
            }
        }
    }

    @Test
    fun generatedImagesAreExposedOnceAndReplayPrivately() = runBlocking<Unit> {
        TestServer { exchange, index ->
            exchange.reply(if (index == 0) generated else frames("responses", "answer"))
        }.use { server ->
            val provider = OpenAI("test", server.url, server.client)
            val assistant = agent {
                id = "artist"
                sessionScope { SessionOwner("org", "user") }
                model = provider.responses("demo") { imageGeneration = ImageGeneration(partialImages = 1) }
            }
            val events = assistant.stream("paint", "s").toList()
            assertEquals(1, events.count { it.payload is ImagePreview })
            assertEquals(1, events.count { it.payload is ImageEnd })
            val result = assertIs<ExecutionResult.Completed>(assertIs<ExecutionEnd>(events.last().payload).result)
            assertEquals(png, assertIs<MediaSource.Inline>(result.images.single().source).base64)
            assertTrue(events.none { it.payload is ToolInputStart || it.payload is ToolStart })
            assertFalse("ig-private" in events.toString())
            assertFalse(png in events.toString())
            val next = assertIs<ExecutionResult.Completed>(assistant.run("describe it", "s"))
            assertTrue(next.images.isEmpty())
            val items = server.requests.last().getValue("input").jsonArray
            assertEquals(Json.parseToJsonElement(snapshot), items[1])
        }
    }

    @Test
    fun failedOrTruncatedImagesAreNotFinalOrCommitted() = runBlocking<Unit> {
        val partial = generated.take(2) +
            """{"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"}}}"""
        for (scenario in listOf(partial, generated.dropLast(1), generated.map { it.replace(png, "broken!") })) {
            TestServer { exchange, _ -> exchange.reply(scenario) }.use { server ->
                val assistant = agent {
                    model = OpenAI("test", server.url, server.client).responses("demo") { imageGeneration = ImageGeneration() }
                }
                val events = assistant.stream("draw").toList()
                assertTrue(events.none { it.payload is ImageEnd })
                val result = assertIs<ExecutionEnd>(events.last().payload).result
                if (scenario == partial) assertTrue(assertIs<ExecutionResult.Incomplete>(result).images.isEmpty())
                else assertIs<ExecutionResult.Failed>(result)
                assertEquals(0, result.completedTurns)
            }
        }
    }

    @Test
    fun videoReadIsPairedOnTheServerAndNeverDispatchedLocally() = runBlocking<Unit> {
        val read = """{"type":"video_read_call","id":"vr1","call_id":"read","execution":"server","status":"completed"}"""
        val output = """{"type":"video_read_call_output","id":"vr2","call_id":"read","execution":"server","status":"completed","output":{"frames":[{"data":"private-frame"}]}}"""
        val response = """{"type":"response.completed","response":{"status":"completed","output":[$read,$output,$caption]}}"""
        TestServer { exchange, _ -> exchange.reply(listOf(response)) }.use { server ->
            val assistant = agent {
                model = server.model("responses")
                tools { tool("video_read", "local") { error("Must not run") } }
            }
            val message = UserMessage(VideoBlock(MediaSource.FileId("file-1")), TextBlock("watch"))
            val events = assistant.stream(message).toList()
            val result = assertIs<ExecutionResult.Completed>(assertIs<ExecutionEnd>(events.last().payload).result)
            assertEquals("done", result.text)
            assertEquals(1, server.requests.size)
            assertTrue(events.none {
                it.payload is ToolInputStart || it.payload is ToolInputDelta || it.payload is ToolInputEnd ||
                    it.payload is ToolStart || it.payload is ToolEnd
            })
            assertFalse("private-frame" in events.toString())
            assertFalse("file-1" in events.toString())
            assertEquals(2, server.requests.single().getValue("tools").jsonArray.size)
        }
    }
}
