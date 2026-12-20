package org.koaks.core

import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Reject unsupported descriptors at construction instead of advertising an inaccurate schema. */
internal fun parameterSchema(descriptor: SerialDescriptor): String {
    require(descriptor.kind == StructureKind.CLASS && !descriptor.isInline) {
        "Tool input must be a serializable class"
    }
    return descriptor.schema(emptySet()).toString()
}

private fun SerialDescriptor.schema(ancestors: Set<String>): JsonObject {
    require(serialName !in ancestors) { "Recursive tool input: $serialName" }
    val path = ancestors + serialName
    val descriptor = this
    val schema = buildJsonObject {
        when (descriptor.kind) {
            StructureKind.CLASS, StructureKind.OBJECT -> {
                put("type", "object")
                val required = mutableListOf<JsonPrimitive>()
                put("properties", buildJsonObject {
                    for (i in 0 until elementsCount) {
                        val key = getElementName(i)
                        put(key, getElementDescriptor(i).schema(path))
                        if (!isElementOptional(i)) required += JsonPrimitive(key)
                    }
                })
                put("required", JsonArray(required))
                put("additionalProperties", false)
            }
            StructureKind.LIST -> {
                put("type", "array")
                put("items", getElementDescriptor(0).schema(path))
            }
            StructureKind.MAP -> {
                require(getElementDescriptor(0).kind == PrimitiveKind.STRING) { "Tool map keys must be strings" }
                put("type", "object")
                put("additionalProperties", getElementDescriptor(1).schema(path))
            }
            SerialKind.ENUM -> {
                put("type", "string")
                put("enum", JsonArray(List(elementsCount) { JsonPrimitive(getElementName(it)) }))
            }
            PrimitiveKind.STRING, PrimitiveKind.CHAR -> put("type", "string")
            PrimitiveKind.BOOLEAN -> put("type", "boolean")
            PrimitiveKind.DOUBLE, PrimitiveKind.FLOAT -> put("type", "number")
            is PrimitiveKind -> put("type", "integer")
            else -> throw IllegalArgumentException("Unsupported tool input: $serialName")
        }
    }
    if (!isNullable) return schema
    return buildJsonObject {
        put("anyOf", JsonArray(listOf(schema, buildJsonObject { put("type", "null") })))
    }
}
