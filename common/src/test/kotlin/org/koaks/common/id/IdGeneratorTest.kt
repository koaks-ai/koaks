package org.koaks.common.id

import java.util.UUID
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals

class IdGeneratorTest {
    @Test
    fun concurrentCallsProduceDistinctCanonicalV4Uuids() {
        val ids = Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            List(64) { executor.submit<String> { IdGenerator.nextId() } }.map { it.get() }
        }

        assertEquals(ids.size, ids.toSet().size)
        for (id in ids) {
            val uuid = UUID.fromString(id)
            assertEquals(4, uuid.version())
            assertEquals(uuid.toString(), id)
        }
    }
}
