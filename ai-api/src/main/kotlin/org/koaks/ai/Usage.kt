package org.koaks.ai

/** Token totals for one generation. Input includes cached tokens and output includes reasoning tokens. */
data class Usage(
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheReadInputTokens: Long? = null,
    val cacheWriteInputTokens: Long? = null,
    val reasoningTokens: Long? = null,
) {
    init {
        require(inputTokens >= 0 && outputTokens >= 0) { "Negative token count" }
        require((cacheReadInputTokens ?: 0) in 0..inputTokens)
        require((cacheWriteInputTokens ?: 0) in 0..(inputTokens - (cacheReadInputTokens ?: 0)))
        require((reasoningTokens ?: 0) in 0..outputTokens)
    }

    operator fun plus(other: Usage) = Usage(
        Math.addExact(inputTokens, other.inputTokens),
        Math.addExact(outputTokens, other.outputTokens),
        sumKnown(cacheReadInputTokens, other.cacheReadInputTokens),
        sumKnown(cacheWriteInputTokens, other.cacheWriteInputTokens),
        sumKnown(reasoningTokens, other.reasoningTokens),
    )

    private fun sumKnown(a: Long?, b: Long?): Long? =
        if (a == null || b == null) null else Math.addExact(a, b)
}
