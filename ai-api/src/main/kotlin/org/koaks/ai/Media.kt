package org.koaks.ai

import java.net.URI
import java.util.Base64

/** A reference or an immutable snapshot. Koaks never downloads a URL or uploads a file implicitly. */
sealed class MediaSource {
    data class Url(val url: String) : MediaSource() {
        init {
            val uri = runCatching { URI(url) }.getOrNull()
            require(uri != null && (uri.scheme == "https" || uri.scheme == "http") &&
                uri.host != null && uri.userInfo == null) { "Expected an HTTP(S) media URL without user info" }
        }
    }

    data class FileId(val id: String) : MediaSource() {
        init { require(id.isNotBlank()) { "A provider file id is required" } }
    }

    /** Supply raw Base64 without a data URL prefix, or pass the file bytes directly. */
    data class Inline(val mediaType: String, val base64: String) : MediaSource() {
        constructor(mediaType: String, bytes: ByteArray) : this(mediaType, Base64.getEncoder().encodeToString(bytes))

        init {
            require(MIME.matches(mediaType)) { "Expected a lowercase MIME type" }
            require(base64.isNotEmpty()) { "Empty media data" }
            try {
                Base64.getDecoder().decode(base64)
            } catch (_: IllegalArgumentException) {
                throw IllegalArgumentException("Invalid Base64 media data")
            }
        }

        fun bytes(): ByteArray = Base64.getDecoder().decode(base64)

        private companion object {
            val MIME = Regex("[a-z0-9][a-z0-9.+-]*/[a-z0-9][a-z0-9.+_-]*")
        }
    }

    final override fun toString(): String = "MediaSource(redacted)"
}

data class ImageBlock(val source: MediaSource) : InputBlock, ContentBlock {
    init { source.requireType("image/") }

    /** Decode an inline input or generated image. No network I/O is performed. */
    fun bytes(): ByteArray = checkNotNull(source as? MediaSource.Inline) { "Image is not inline" }.bytes()
}

data class FileBlock(val source: MediaSource, val filename: String? = null) : InputBlock {
    init {
        require(filename == null || (filename.isNotBlank() && filename.none { it.isISOControl() })) {
            "Invalid filename"
        }
    }

    override fun toString(): String = "FileBlock(redacted)"
}

data class AudioBlock(val source: MediaSource, val sampleRate: Int? = null) : InputBlock {
    init {
        source.requireType("audio/")
        if (source is MediaSource.Inline && source.mediaType == "audio/pcm") {
            require(sampleRate != null && sampleRate in 8000..48000) { "PCM needs a sample rate of 8000..48000 Hz" }
        } else {
            require(sampleRate == null || (source is MediaSource.FileId && sampleRate in 8000..48000)) {
                "Only PCM accepts a sample rate"
            }
        }
    }
}

data class VideoBlock(val source: MediaSource) : InputBlock {
    init { source.requireType("video/") }
}

private fun MediaSource.requireType(prefix: String) {
    require(this !is MediaSource.Inline || mediaType.startsWith(prefix)) { "Wrong media type for this block" }
}

/** The adapter cannot represent an input on the selected protocol. */
class UnsupportedModelInputException(message: String) : IllegalArgumentException(message)
