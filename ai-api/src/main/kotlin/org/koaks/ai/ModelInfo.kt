package org.koaks.ai

/** Stable identity of a model at a particular provider and protocol. */
data class ModelRef(val provider: String, val id: String, val protocol: String) {
    init {
        require(provider.isNotBlank() && id.isNotBlank() && protocol.isNotBlank()) {
            "Provider, model id and protocol are required"
        }
    }
}

/** Per-request token capacities. A null capacity is unknown. */
data class ModelLimits(
    val contextWindow: Int? = null,
    val maxInputTokens: Int? = null,
    val maxOutputTokens: Int? = null,
) {
    init {
        require(contextWindow == null || contextWindow > 0) { "Expected a positive context window" }
        require(maxInputTokens == null || maxInputTokens > 0) { "Expected a positive input limit" }
        require(maxOutputTokens == null || maxOutputTokens > 0) { "Expected a positive output limit" }
    }
}

enum class Modality { Text, Image, Audio, Video, File }

/** Capabilities declared by the host for this model. An empty set leaves that category unspecified. */
data class ModelCapabilities(
    val input: Set<Modality>,
    val output: Set<Modality>,
    val reasoningEfforts: Set<ReasoningEffort> = emptySet(),
) {
    /** Check the declared capabilities before admitting a request, without starting a stream. */
    fun checkInput(request: ModelRequest) {
        val effort = request.reasoningEffort
        if (effort != null && reasoningEfforts.isNotEmpty() && effort !in reasoningEfforts) {
            throw UnsupportedModelInputException("Unsupported reasoning effort")
        }
        if (input.isEmpty()) return
        for (message in request.messages) {
            if (message !is UserMessage) continue
            for (block in message.blocks) {
                val modality = when (block) {
                    is TextBlock -> Modality.Text
                    is ImageBlock -> Modality.Image
                    is AudioBlock -> Modality.Audio
                    is VideoBlock -> Modality.Video
                    is FileBlock -> Modality.File
                }
                if (modality !in input) throw UnsupportedModelInputException("Unsupported input modality: $modality")
            }
        }
    }
}

/** Metadata safe to share with policies. Default reasoning effort and connection details stay on the model. */
data class ModelInfo(
    val ref: ModelRef,
    val limits: ModelLimits = ModelLimits(),
    val capabilities: ModelCapabilities = ModelCapabilities(emptySet(), emptySet()),
)
