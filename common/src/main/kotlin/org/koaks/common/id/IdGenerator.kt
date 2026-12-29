package org.koaks.common.id

import java.util.UUID

/** Generates opaque identifiers for Koaks executions. */
object IdGenerator {
    fun nextId(): String = UUID.randomUUID().toString()
}
