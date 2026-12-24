package org.koaks.ai.providers.protocol

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.*
import org.koaks.ai.ToolSchema

/** Request variants define their own wire fields. Some variants, like input messages, have no type. */
@OptIn(ExperimentalSerializationApi::class)
internal val requestJson = Json {
    explicitNulls = false
    encodeDefaults = true
    classDiscriminatorMode = ClassDiscriminatorMode.NONE
}

internal val incomingJson = Json { ignoreUnknownKeys = true }

/** A null result represents a provider error. Never copy parser diagnostics or the raw body into errors. */
internal fun <F : Any> Json.decodeFrame(
    serializer: DeserializationStrategy<F>,
    data: String,
    event: String?,
): F? {
    try {
        val frame = parseToJsonElement(data).jsonObject
        if (event == "error" || frame["error"] is JsonObject || frame["type"] == JsonPrimitive("error")) return null
        val tagged = if (event != null && "type" !in frame) JsonObject(frame + ("type" to JsonPrimitive(event))) else frame
        return decodeFromJsonElement(serializer, tagged)
    } catch (_: IllegalArgumentException) {
        malformed("Invalid model event")
    }
}

internal fun parseObject(value: String): JsonObject? = try {
    incomingJson.parseToJsonElement(value) as? JsonObject
} catch (_: IllegalArgumentException) {
    null
}

internal fun ToolSchema.schema() = parseObject(parameters) ?: malformed("Invalid tool schema")
