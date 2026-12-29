package org.koaks.ai

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ModelConfigTest {
    private val ref = ModelRef("host", "demo", "script")
    private val request = ModelRequest(listOf(UserMessage("hello")))

    @Test
    fun modelSnapshotsTheBuilderAndAllCapabilitySets() {
        val input = mutableSetOf(Modality.Text, Modality.Image)
        val output = mutableSetOf(Modality.Text)
        val efforts = mutableSetOf(ReasoningEffort.High)
        lateinit var builder: ModelConfig
        val model = eventModel(ref, {
            builder = this
            limits = ModelLimits(contextWindow = 128_000, maxInputTokens = 96_000, maxOutputTokens = 16_384)
            capabilities = ModelCapabilities(input, output, efforts)
            reasoningEffort = ReasoningEffort.High
        }) { error("Preparing a request must not start the producer") }

        input.clear()
        output.clear()
        efforts.clear()
        builder.limits = ModelLimits()
        builder.reasoningEffort = null
        assertEquals(ref, model.info.ref)
        assertEquals(ModelLimits(128_000, 96_000, 16_384), model.info.limits)
        val caps = model.info.capabilities
        assertEquals(setOf(Modality.Text, Modality.Image), caps.input)
        assertEquals(setOf(Modality.Text), caps.output)
        assertEquals(setOf(ReasoningEffort.High), caps.reasoningEfforts)
        assertFailsWith<UnsupportedOperationException> { (caps.input as MutableSet).clear() }

        val prepared = model.prepare(request)
        assertEquals(request.copy(maxOutputTokens = 16_384, reasoningEffort = ReasoningEffort.High), prepared)
        assertSame(prepared, model.prepare(prepared))
        assertNull(request.maxOutputTokens)
        assertNull(request.reasoningEffort)
    }

    @Test
    fun streamAndGenerateApplyTheSameRulesAndLeaveLaterCallsAlone() = runBlocking<Unit> {
        val seen = mutableListOf<ModelRequest>()
        val model = eventModel(ref, {
            limits = ModelLimits(maxOutputTokens = 100)
            reasoningEffort = ReasoningEffort.High
        }) {
            seen += it
            ModelFinish(FinishReason.Stop)
        }
        val stream = model.stream(request)
        assertTrue(seen.isEmpty())
        stream.toList()
        model.generate(request.copy(maxOutputTokens = 80, reasoningEffort = ReasoningEffort.None))
        model.stream(request.copy(maxOutputTokens = 120)).toList()
        model.generate(request)
        assertEquals(listOf(100, 80, 100, 100), seen.map { it.maxOutputTokens })
        assertEquals(
            listOf(ReasoningEffort.High, ReasoningEffort.None, ReasoningEffort.High, ReasoningEffort.High),
            seen.map { it.reasoningEffort },
        )
    }

    @Test
    fun undeclaredLimitsRemainUnknownAndInvalidValuesAreRejected() {
        val model = eventModel(ref) { error("unexpected generation") }
        assertEquals(ModelLimits(), model.info.limits)
        assertSame(request, model.prepare(request))
        assertFailsWith<IllegalArgumentException> { ModelLimits(contextWindow = 0) }
        assertFailsWith<IllegalArgumentException> { ModelLimits(maxInputTokens = -1) }
        assertFailsWith<IllegalArgumentException> { ModelLimits(maxOutputTokens = 0) }
        assertFailsWith<IllegalArgumentException> { model.prepare(request.copy(maxOutputTokens = 0)) }
        assertFailsWith<IllegalArgumentException> { ModelLimits(maxOutputTokens = -1) }
    }

    @Test
    fun declaredInputsAndEffortsAreCheckedBeforeGeneration() = runBlocking<Unit> {
        val textOnly = ModelCapabilities(setOf(Modality.Text), setOf(Modality.Text), setOf(ReasoningEffort.Low))
        assertFailsWith<IllegalArgumentException> {
            eventModel(ref, {
                capabilities = textOnly
                reasoningEffort = ReasoningEffort.High
            }) { error("unexpected generation") }
        }
        val model = eventModel(ref, { capabilities = textOnly }) { error("unexpected generation") }
        assertFailsWith<UnsupportedModelInputException> {
            model.generate(request.copy(reasoningEffort = ReasoningEffort.High))
        }
        val message = UserMessage(ImageBlock(MediaSource.FileId("image")))
        assertFailsWith<UnsupportedModelInputException> { model.stream(ModelRequest(listOf(message))).toList() }
    }
}
