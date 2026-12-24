package org.koaks.ai.providers

import kotlinx.coroutines.runBlocking
import org.koaks.ai.ModelProtocolException
import org.koaks.ai.providers.transport.readEvents
import java.io.ByteArrayInputStream
import java.nio.charset.MalformedInputException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SseReaderTest {
    @Test
    fun unicodeAcrossReadsAndMixedLineEndings() = runBlocking<Unit> {
        val body = "\uFEFF: ping\r\nevent: sample\rdata: 草稿\r\ndata:  second\n\ndata: [DONE]\n\n"
        val input = object : ByteArrayInputStream(body.toByteArray()) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 1))
        }
        val seen = mutableListOf<Pair<String, String?>>()
        readEvents(input, 1000) { data, name -> seen.add(data to name) }
        assertEquals(listOf("草稿\n second" to "sample", "[DONE]" to null), seen)
        assertFailsWith<ModelProtocolException> {
            readEvents("data: truncated".byteInputStream(), 1000) { _, _ -> error("incomplete") }
        }
        val invalid = "data: ".toByteArray() + byteArrayOf(0xC3.toByte()) + "\n\n".toByteArray()
        assertFailsWith<MalformedInputException> {
            readEvents(invalid.inputStream(), 1000) { _, _ -> error("invalid UTF-8") }
        }
    }
}
