package org.koaks.ai

import org.koaks.common.annotation.KoaksDSL

/** Builder for a single model. Each factory call starts with a fresh configuration. */
@KoaksDSL
open class ModelConfig internal constructor() {
    var limits: ModelLimits = ModelLimits()
    var capabilities: ModelCapabilities = ModelCapabilities(emptySet(), emptySet())

    /** Default effort for requests that leave it unset. */
    var reasoningEffort: ReasoningEffort? = null

    internal fun snapshot(ref: ModelRef): ModelInfo {
        val effort = reasoningEffort
        val caps = capabilities
        require(effort == null || caps.reasoningEfforts.isEmpty() || effort in caps.reasoningEfforts) {
            "Default reasoning effort is unavailable for this model"
        }
        return ModelInfo(
            ref, limits,
            ModelCapabilities(
                java.util.Set.copyOf(caps.input),
                java.util.Set.copyOf(caps.output),
                java.util.Set.copyOf(caps.reasoningEfforts),
            ),
        )
    }
}
