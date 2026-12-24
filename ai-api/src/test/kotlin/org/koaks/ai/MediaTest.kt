package org.koaks.ai

import kotlinx.coroutines.runBlocking
import kotlin.test.*

class MediaTest {
    @Test
    fun userInputSnapshotsTheBytesAndKeepsTextInOrder() {
        val bytes = byteArrayOf(1, 2, 3)
        val image = ImageBlock(MediaSource.Inline("image/png", bytes))
        val parts = mutableListOf<InputBlock>(TextBlock("first"), image, TextBlock("last"))
        val message = UserMessage(parts)
        bytes.fill(0)
        parts.clear()
        assertEquals("firstlast", message.text)
        assertEquals(3, message.blocks.size)
        assertContentEquals(byteArrayOf(1, 2, 3), image.bytes())
        assertFalse("AQID" in image.toString())
        assertFalse("secret" in ImageBlock(MediaSource.Url("https://host/a?token=secret")).toString())
        assertEquals(UserMessage("first"), UserMessage(TextBlock("first")))
        assertFailsWith<IllegalArgumentException> { UserMessage(emptyList()) }
        assertFailsWith<IllegalArgumentException> { MediaSource.Url("file:///home/private") }
        assertFailsWith<IllegalArgumentException> { MediaSource.Inline("image/png", "invalid!") }
        assertFailsWith<IllegalArgumentException> { ImageBlock(MediaSource.Inline("audio/wav", bytes)) }
        assertFailsWith<IllegalArgumentException> { AudioBlock(MediaSource.Inline("audio/pcm", bytes)) }
    }

    @Test
    fun onlyFinalImagesOccupyTheirOriginalPositions() = runBlocking<Unit> {
        val png = ImageBlock(MediaSource.Inline("image/png", "AQID"))
        val model = eventModel(ModelRef("demo", "image", "test")) {
            emit(ModelEvent.ImageStart("i"))
            emit(ModelEvent.ImagePreview("i", 0, png))
            emit(ModelEvent.TextStart("t"))
            emit(ModelEvent.TextEnd("t", "caption"))
            emit(ModelEvent.ImageEnd("i", png))
            ModelFinish(FinishReason.Stop)
        }
        val response = model.generate(ModelRequest(listOf(UserMessage("draw"))))
        assertEquals(listOf(png, TextBlock("caption")), response.message.blocks)
        assertEquals(listOf(png), response.message.images)
        assertEquals("caption", response.message.text)
        val fold = ResponseFold()
        fold.accept(ModelEvent.ImageStart("i"))
        fold.accept(ModelEvent.ImagePreview("i", 0, png))
        assertTrue(fold.complete(ModelFinish(FinishReason.Length)).message.images.isEmpty())
        assertFailsWith<ModelProtocolException> { fold.complete(ModelFinish(FinishReason.Stop)) }
        fold.accept(ModelEvent.ImageEnd("i", png))
        assertFailsWith<ModelProtocolException> { fold.accept(ModelEvent.ImageEnd("i", png)) }
    }
}
