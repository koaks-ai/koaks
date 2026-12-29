package org.koaks.ai.providers

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import org.koaks.ai.*
import org.koaks.ai.providers.protocol.Protocol
import org.koaks.ai.providers.protocol.chat.ChatCompletions
import org.koaks.ai.providers.protocol.messages.Messages
import org.koaks.ai.providers.protocol.responses.Responses
import org.koaks.core.agent
import org.koaks.core.run
import org.koaks.core.stream
import org.koaks.framework.*
import org.koaks.runtime.*
import kotlin.test.*

class MultimodalTest {
    @Serializable
    private data class Save(val title: String)

    private val image = ImageBlock(MediaSource.Inline("image/png", "AQID"))
    private val url = MediaSource.Url("https://example.com/media")
    private val pdf = FileBlock(MediaSource.Inline("application/pdf", "JVBERg=="), "notes.pdf")
    private val audio = AudioBlock(MediaSource.Inline("audio/wav", "UklGRg=="))
    private val video = VideoBlock(MediaSource.FileId("file-video"))

    private fun body(protocol: Protocol, vararg blocks: InputBlock): JsonObject {
        val request = ModelRequest(listOf(UserMessage(*blocks)), maxOutputTokens = 50)
        return Json.parseToJsonElement(protocol.encode("demo", request)).jsonObject
    }

    private fun JsonObject.content(name: String = "messages"): JsonArray =
        getValue(name).jsonArray.first().jsonObject.getValue("content").jsonArray

    private fun checkParts(expected: String, actual: JsonArray) {
        assertEquals(Json.parseToJsonElement(expected), actual)
    }

    @Test
    fun chatEncodesInterleavedMediaAndOptInVideoUrls() {
        val parts = body(
            ChatCompletions(videoUrl = true), TextBlock("read"), image, ImageBlock(url), pdf, audio,
            TextBlock("then"), VideoBlock(url), VideoBlock(MediaSource.Inline("video/mp4", "AQID")),
            FileBlock(MediaSource.FileId("pdf1")),
        ).content()
        checkParts("""[
          {"type":"text","text":"read"},
          {"type":"image_url","image_url":{"url":"data:image/png;base64,AQID"}},
          {"type":"image_url","image_url":{"url":"https://example.com/media"}},
          {"type":"file","file":{"filename":"notes.pdf","file_data":"data:application/pdf;base64,JVBERg=="}},
          {"type":"input_audio","input_audio":{"data":"UklGRg==","format":"wav"}},
          {"type":"text","text":"then"},
          {"type":"video_url","video_url":{"url":"https://example.com/media"}},
          {"type":"video_url","video_url":{"url":"data:video/mp4;base64,AQID"}},
          {"type":"file","file":{"file_id":"pdf1"}}
        ]""", parts)
    }

    @Test
    fun responsesEncodesFileIdsDataUrlsAudioAndHostedVideoRead() {
        val request = body(
            Responses(), image, ImageBlock(url), ImageBlock(MediaSource.FileId("photo")), pdf, FileBlock(url),
            FileBlock(MediaSource.FileId("doc")), TextBlock("compare"), audio,
            AudioBlock(MediaSource.FileId("voice")), AudioBlock(MediaSource.Inline("audio/pcm", "AQID"), 16000),
            video,
        )
        checkParts("""[
          {"type":"input_image","image_url":"data:image/png;base64,AQID"},
          {"type":"input_image","image_url":"https://example.com/media"},
          {"type":"input_image","file_id":"photo"},
          {"type":"input_file","filename":"notes.pdf","file_data":"data:application/pdf;base64,JVBERg=="},
          {"type":"input_file","file_url":"https://example.com/media"},
          {"type":"input_file","file_id":"doc"},
          {"type":"input_text","text":"compare"},
          {"type":"input_audio","audio_url":"data:audio/wav;base64,UklGRg=="},
          {"type":"input_audio","file_id":"voice"},
          {"type":"input_audio","audio_url":"data:audio/pcm;base64,AQID","format":{"type":"audio/pcm","sample_rate":16000}},
          {"type":"input_video_reference","file_id":"file-video","execution":"server"}
        ]""", request.content("input"))
        checkParts("""[{"type":"video_read","execution":"server"}]""", request.getValue("tools").jsonArray)
        assertNull(body(Responses(), image)["tools"])
    }

    @Test
    fun messagesPreservesNestedSourceTypesAndTextDocuments() {
        val parts = body(
            Messages, image, TextBlock("read"), ImageBlock(url), ImageBlock(MediaSource.FileId("img")),
            pdf, FileBlock(url), FileBlock(MediaSource.FileId("doc")), FileBlock(MediaSource.Inline("text/plain", "aGk=")),
        ).content()
        checkParts("""[
          {"type":"image","source":{"type":"base64","media_type":"image/png","data":"AQID"}},
          {"type":"text","text":"read"},
          {"type":"image","source":{"type":"url","url":"https://example.com/media"}},
          {"type":"image","source":{"type":"file","file_id":"img"}},
          {"type":"document","title":"notes.pdf","source":{"type":"base64","media_type":"application/pdf","data":"JVBERg=="}},
          {"type":"document","source":{"type":"url","url":"https://example.com/media"}},
          {"type":"document","source":{"type":"file","file_id":"doc"}},
          {"type":"document","source":{"type":"text","media_type":"text/plain","data":"hi"}}
        ]""", parts)
    }

    @Test
    fun unsupportedInputsAreRejectedBeforeSendingAnything() = runBlocking<Unit> {
        TestServer { _, _ -> error("unexpected HTTP request") }.use { server ->
            for ((name, block) in listOf(
                "messages" to audio, "messages" to video, "chat" to VideoBlock(url),
                "chat" to FileBlock(url), "responses" to VideoBlock(url), "responses" to AudioBlock(url),
            )) {
                val model = server.model(name)
                val input = UserMessage(TextBlock("secret prompt"), block)
                val failure = assertFailsWith<UnsupportedModelInputException> {
                    model.generate(ModelRequest(listOf(input)))
                }
                assertFalse("secret prompt" in failure.toString())
                val result = agent { this.model = model }.use { it.run(input) }
                assertEquals("unsupported_input", assertIs<ExecutionResult.Failed>(result).reason)
            }
            assertTrue(server.requests.isEmpty())
        }
    }

    @Test
    fun mediaSurvivesToolsAndSessionReloadWithoutLeakingInput() = runBlocking<Unit> {
        for (name in protocols.keys) {
            TestServer { exchange, index ->
                exchange.reply(frames(name, if (index == 0) "save" else "answer"))
            }.use { server ->
                val store = InMemorySessionStore()
                val key = SessionKey(SessionOwner("tenant", "user"), "test", "session")
                val input = UserMessage(TextBlock("save"), image, pdf)
                val snapshots = mutableListOf<UserMessage>()
                val assistant = agent(AgentRuntime(store)) {
                    model = server.model(name)
                    id = key.agentId
                    sessionScope { key.owner }
                    hooks { onExecution { before { snapshots.add(it.context.execution.input) } } }
                    tools { tool<Save>("save", "Save") { draft -> draft.title } }
                }
                val events = assistant.stream(input, key.sessionId).toList()
                assertIs<ExecutionResult.Completed>(assertIs<ExecutionEnd>(events.last().payload).result)
                assertFalse("AQID" in events.toString())
                assertSame(input, snapshots.single())
                assertSame(input, store.load(key)!!.turns.first().input)
                assertIs<ExecutionResult.Completed>(assistant.run("next", key.sessionId))
                assertEquals(3, server.requests.size)
                for (request in server.requests) {
                    val content = request.content(if (name == "responses") "input" else "messages")
                    assertTrue("AQID" in content.toString())
                    assertTrue("JVBERg==" in content.toString())
                }
            }
        }
    }
}
