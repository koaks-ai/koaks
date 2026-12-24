package org.koaks.ai

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class UsageTest {
    @Test
    fun detailsAreSubsetsAndUnknownIsNotZero() {
        val usage = Usage(30, 10, 20, 2, 4)
        assertEquals(Usage(60, 20, 40, 4, 8), usage + usage)
        assertEquals(Usage(31, 11, 20, null, 4), usage + Usage(1, 1, 0, null, 0))
        assertEquals(Usage(31, 11), usage + Usage(1, 1))
        assertFailsWith<IllegalArgumentException> { Usage(1, 1, 1, 1) }
        assertFailsWith<IllegalArgumentException> { Usage(1, 1, reasoningTokens = 2) }
        assertFailsWith<ArithmeticException> { usage + Usage(Long.MAX_VALUE, 1) }
    }
}
