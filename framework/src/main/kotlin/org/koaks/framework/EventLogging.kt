package org.koaks.framework

/** A final representation keeps Kotlin's generated data-class toString from logging raw arguments. */
sealed class RedactedToolInput {
    abstract val callId: String

    final override fun toString(): String = "${javaClass.simpleName}(callId=$callId, delta=<redacted>)"
}
