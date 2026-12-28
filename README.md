# <img src="docs/assets/koaks-logo.svg" alt="Koaks 2.0" width="288">

[中文](README-zh.md) · [Design document](docs/koaks-2.0-design.md) · [Apache 2.0](LICENSE)

Koaks 2.0 is a Kotlin/JVM framework for server-side agents. An agent definition is reusable. Each request gets its own execution context and event stream.

The loop supports multiple model turns, typed local tools, approvals, context and budget policies, and in-memory sessions. `ai-api` includes adapters for OpenAI Chat Completions, OpenAI Responses and Anthropic Messages. Subagents and persistent storage are planned.

## Build

Use JDK 21 and the Gradle wrapper. The default tests use scripted models and local HTTP servers and require no API keys.

```sh
./gradlew clean build
```

| Module | Responsibility | Direct project dependencies |
| --- | --- | --- |
| [agent](agent) | `agent { }`, `run`, `stream` | framework, runtime |
| [runtime](runtime) | Execution IDs, ordered events, session ownership, storage | framework |
| [framework](framework) | Loop, execution context, plugin hooks, events and results | ai-api |
| [ai-api](ai-api) | Model interface, messages, streaming events, OpenAI and Anthropic adapters | None |

The `:agent` module publishes as `org.koaks:koaks`.

## Quick start

[QuickStart.kt](examples/src/main/kotlin/examples/QuickStart.kt) defines a weather assistant with `agent { }` and asks about the weather in Hangzhou. The model calls `get_weather` to fetch temperature, precipitation and wind speed from [Open-Meteo](https://open-meteo.com/en/docs). The example collects `assistant.stream(...)` once and prints every event from `ExecutionStart` through `ExecutionEnd`, including the final answer.

Set `API_KEY`, `BASE_URL` and `MODEL_ID` at the top of `QuickStart.kt`. Keep real keys out of commits. Leaving `API_KEY` blank loads the Git-ignored `examples/local.properties` file shown in the [configuration template](examples/local.properties.example). Choose an OpenAI Responses-compatible model that supports tool calls. Running the example calls a live model and may incur charges.

Run this command from the repository root.

```sh
./gradlew -q :examples:run
```

## Connect to a model service

For standalone model calls, use `implementation(project(":ai-api"))` inside this repository or the matching version of `org.koaks:ai-api` once published. For agents, `org.koaks:koaks` brings in `ai-api` transitively.

```kotlin
import org.koaks.ai.ModelRequest
import org.koaks.ai.UserMessage
import org.koaks.ai.providers.OpenAI

suspend fun answer(modelId: String, prompt: String): String {
    val key = requireNotNull(System.getenv("OPENAI_API_KEY"))
    return OpenAI(key).use { openai ->
        val llm = openai.responses(modelId)
        val request = ModelRequest(listOf(UserMessage(prompt)))
        llm.generate(request).message.text
    }
}
```

You can also use `openai.chatCompletions(modelId)` or `org.koaks.ai.providers.Anthropic(key).messages(modelId)`. Both providers accept a `baseUrl` including the API version, such as `https://example.com/v1`. For a keyless local server use `OpenAI(null, baseUrl)`. Messages defaults to 4096 output tokens. When both the request and provider specify a limit, the lower one wins.

[`Model.generate`](ai-api/src/main/kotlin/org/koaks/ai/Model.kt) is a default interface method. It collects `stream()` once and returns the response from the final `ModelEvent.End`. Use `llm.generate(request) { event -> … }` to observe content as it arrives. To observe every event including the terminal event, collect `llm.stream(request)` directly. Calling both sends two requests.

Servers can share a provider instance and close it at shutdown. The application owns any JDK `HttpClient` it supplies.

### Reasoning effort

All three model factories accept `reasoningEffort`. This example sets a medium default and uses high effort for one request.

```kotlin
import org.koaks.ai.*
import org.koaks.ai.providers.OpenAI

suspend fun analyze(client: OpenAI, modelId: String, question: String): ModelResponse {
    val model = client.responses(modelId, reasoningEffort = ReasoningEffort.Medium)
    val request = ModelRequest(
        messages = listOf(UserMessage(question)),
        reasoningEffort = ReasoningEffort.High,
    )
    return model.generate(request)
}
```

| API | Request field | Supported Koaks `ReasoningEffort` values |
| --- | --- | --- |
| [OpenAI Chat Completions](https://developers.openai.com/api/docs/guides/reasoning) | `reasoning_effort` | `None`, `Minimal`, `Low`, `Medium`, `High`, `XHigh`, `Max` |
| [OpenAI Responses](https://developers.openai.com/api/docs/guides/reasoning) | `reasoning.effort` | Same as above |
| [Anthropic Messages](https://platform.claude.com/docs/en/build-with-claude/effort) | `output_config.effort` | `Low`, `Medium`, `High`, `XHigh`, `Max` |

A null request value inherits the model setting. If both are null, Koaks omits the field. `None` explicitly sends `none`. Available levels depend on the model. Koaks never silently lowers the level. Higher effort leaves `maxOutputTokens` unchanged and does not guarantee a visible reasoning summary.

Set `reasoningEffort = ReasoningEffort.Medium` inside `agent { }` for an Agent default. Use `hooks { onModel { before { it.reasoningEffort = ReasoningEffort.High } } }` to adjust the current request. Each turn starts with the Agent default.

## Try a local model

To integrate an SDK, emit normalized `ModelEvent.Content` events through `eventModel` and return `ModelFinish` once the provider confirms completion. Each collection has its own [ResponseFold](ai-api/src/main/kotlin/org/koaks/ai/ResponseFold.kt). It accumulates text and public reasoning summaries, collects tool calls and assembles the `AssistantMessage`. Adapters only need to implement streaming.

```kotlin
import kotlinx.coroutines.runBlocking
import org.koaks.ai.*
import org.koaks.core.agent
import org.koaks.core.run
import org.koaks.framework.ExecutionResult

fun main() = runBlocking {
    val echo = eventModel(ModelRef("local", "echo", "test")) { request ->
        val text = (request.messages.last() as UserMessage).text
        emit(ModelEvent.TextStart("t"))
        emit(ModelEvent.TextDelta("t", text))
        endText("t")
        ModelFinish(FinishReason.Stop)
    }

    agent { model = echo }.use { assistant ->
        val result = assistant.run("Hello, Koaks!")
        if (result is ExecutionResult.Completed) println(result.text)
    }
}
```

[ModelEvent](ai-api/src/main/kotlin/org/koaks/ai/ModelEvent.kt) uses flat names such as `ModelEvent.TextStart`, `ModelEvent.TextDelta` and `ModelEvent.TextEnd`. All content events implement `ModelEvent.Content`. Call `endText(id)` or `endReasoning(id)` to emit `ModelEvent.TextEnd` or `ModelEvent.ReasoningEnd` with the accumulated deltas. If the provider supplies a final value, pass it as the second argument to replace the deltas.

Each `ModelEvent.ToolCallDelta(callId, fragment, executor)` carries the same executor as `ModelEvent.ToolCallStart`. If the provider gives you only the complete call, emit `ModelEvent.ToolCallEnd(call)` and `ai-api` supplies `ModelEvent.ToolCallStart`. Once the adapter returns `ModelFinish`, `eventModel` emits the single terminal `ModelEvent.End(response)`. See [ScriptedInventory.kt](examples/src/main/kotlin/examples/ScriptedInventory.kt).

Use `run` for the final result or collect `stream` for the events and final `ExecutionEnd`. Each collection starts a new execution. See [AgentTest](agent/src/test/kotlin/org/koaks/AgentTest.kt) for typed plugin inputs, session isolation and cancellation.

When you reuse a session, model requests include its full committed history by default. Omit `sessionId` to skip session storage.

## Observe an agent execution

The [event printer](examples/src/main/kotlin/examples/AgentEventPrinter.kt) separates turns and shows the sequence, elapsed time, turn, event name and details. `—` marks execution-level events and `T1` and `T2` identify turns. Each text or tool argument fragment gets its own row. Model and execution summaries include token usage.

A live model produces only the events relevant to that run. To see all 27 agent event types in one run, use the offline [inventory example](examples/src/main/kotlin/examples/AgentEvents.kt). It uses a scripted model, sample image file IDs and a simulated approval that always accepts. Koaks runs the tool, trims history and commits the session. No API key is required.

```sh
./gradlew -q :examples:runAgentEvents --args=--scripted
```

Omit `--scripted` to use the live QuickStart model to check the stock of sample item K-21 without the simulated approval. Model calls may incur charges.

```sh
./gradlew -q :examples:runAgentEvents
```

Add `--show-model` to compare both streams in the same collection. Lines marked `↳` show model events, and numbered lines show agent events.

```sh
./gradlew -q :examples:runAgentEvents --args="--scripted --show-model"
```

Collect once and match [public events](framework/src/main/kotlin/org/koaks/framework/AgentEvent.kt) on `event.payload` to follow model calls, context changes, local tools and approvals. The agent maps `ModelEvent.TextDelta` to `TextDelta` and a local `ModelEvent.ToolCallStart` to `ToolInputStart`.

```kotlin
import org.koaks.core.Agent
import org.koaks.core.stream
import org.koaks.framework.*

suspend fun observe(assistant: Agent<Unit>, prompt: String): ExecutionResult {
    var result: ExecutionResult? = null
    assistant.stream(prompt).collect { event ->
        when (val part = event.payload) {
            is ContextInjected -> println("Context ${part.source} (${part.count})")
            is TextDelta -> print(part.text)
            is ModelEnd -> println("Model ${part.status}")
            is ToolInputStart -> println("Preparing ${part.name}")
            is InteractionRequested -> println("Awaiting approval for ${part.name}")
            is InteractionResolved -> println("Interaction ${part.status}")
            is ToolEnd -> println("${part.name} ${part.status}")
            is ExecutionEnd -> result = part.result
            else -> Unit
        }
    }
    return checkNotNull(result)
}
```

**`ToolInputDelta.delta` exposes raw local tool arguments by default.** Fragments can arrive before validation or approval, even if the model later truncates its output. Group them by `executionId`, `turn` and `callId`. Redact them before logging or forwarding to clients. `ToolInputEnd` closes the argument stream. Watch for `ToolStart` to detect execution. Skipped calls go straight to `ToolEnd(Skipped)`. Hosted tool arguments and tool return values stay out of local tool events.

`permissions.handler` still decides approvals. `InteractionResolved(Answered)` covers both acceptance and refusal. A timeout produces `TimedOut` and a handler exception produces `Failed`. Pair notifications by `interactionId`. A missing handler or a direct policy denial skips the tool without an interaction.

Use `events.progress("Indexing", 1, 3)` on a `before` callback argument or tool context to report overall progress, and `events.emitCustom("index.ready", JsonPrimitive(42))` to send custom JSON. Inside a tool, `progress("Reading")` reports progress for that call alone. `ContextInjected` and `ContextTrimmed` report metadata about the effective request. See the [event contract](docs/koaks-2.0-design.md#公开事件契约).

## Multimodal input and image generation

Both `run` and `stream` accept a `UserMessage`. Pass text, an image and a PDF in order as shown below. For standalone model calls, pass the same message to `ModelRequest(listOf(input))`.

```kotlin
import org.koaks.ai.*
import org.koaks.core.Agent
import org.koaks.core.run
import org.koaks.framework.ExecutionResult

suspend fun compare(assistant: Agent<Unit>, png: ByteArray, pdf: ByteArray): ExecutionResult {
    val input = UserMessage(
        TextBlock("Compare this chart with the report."),
        ImageBlock(MediaSource.Inline("image/png", png)),
        FileBlock(MediaSource.Inline("application/pdf", pdf), "report.pdf"),
    )
    return assistant.run(input)
}
```

`MediaSource.Inline` accepts a byte array or a Base64 string without a data URL prefix. `MediaSource.Url` passes an HTTP(S) URL to the provider. `MediaSource.FileId` refers to a file already uploaded to that provider. Koaks never downloads or uploads files implicitly. In-memory sessions retain attachments and resend them with the selected history.

| Content | Chat Completions | Responses | Anthropic Messages |
| --- | --- | --- | --- |
| `ImageBlock` | URL, inline | URL, inline, file ID | URL, inline, file ID |
| `FileBlock` | Inline PDF or PDF file ID | URL, inline, file ID for [supported documents](https://developers.openai.com/api/docs/guides/file-inputs) | Inline or file ID for [PDF and plain text](https://platform.claude.com/docs/en/build-with-claude/files), URL for PDF |
| `AudioBlock` | Inline WAV or MP3 | Inline [audio](https://developers.openai.com/api/docs/guides/audio-understanding) or file ID | Unsupported |
| `VideoBlock` | Opt-in [video_url](https://docs.vllm.ai/en/stable/features/multimodal_inputs/) on compatible endpoints | Uploaded video file ID and server-side [video_read](https://developers.openai.com/api/docs/guides/tools-video-understanding) | Unsupported |

Use `AudioBlock(MediaSource.Inline("audio/wav", wavBytes))` or `VideoBlock(MediaSource.FileId(videoId))`. Only set `chatCompletions(modelId, videoUrl = true)` on gateways that support the video extension. This accepts video URLs and inline video. Supply a filename with its extension for inline documents other than PDFs.

Support depends on the model and provider. If the protocol cannot represent an input, the model throws `UnsupportedModelInputException` and the Agent returns a failure with reason `unsupported_input`. A rejection by the remote model becomes `model_failed`.

### Generate images with Responses

Enable the [image generation tool](https://developers.openai.com/api/docs/guides/tools-image-generation) explicitly. Use a main model that supports it for `modelId`. Optionally select an image model with `ImageGeneration(model = …)`. By default the model chooses whether to generate an image. Set `force = true` to require the tool.

```kotlin
import org.koaks.ai.*
import org.koaks.ai.providers.ImageGeneration
import org.koaks.ai.providers.OpenAI

suspend fun draw(client: OpenAI, modelId: String): List<ByteArray> {
    val model = client.responses(modelId, imageGeneration = ImageGeneration(force = true))
    val request = ModelRequest(listOf(UserMessage("Draw a small wooden cabin in the snow.")))
    val response = model.generate(request)
    check(response.finish == FinishReason.Stop)
    return response.message.images.map { it.bytes() }
}
```

Use `ImageGeneration(partialImages = 2)` to request two previews. When streaming, replace each `ImagePreview` with the final `ImageEnd` for that block ID. `ExecutionResult.Completed.images` contains generated images from the current execution only, excluding previews, inputs and previous executions.

## Tool calls and approvals

A model can request several tools in one turn. Koaks validates the entire batch of call IDs, executes authorized local calls in order, and commits the assistant message and paired results together. The next turn sees those results. A final answer ends the execution.

For typed tools, apply `kotlin("plugin.serialization")` in the module that declares the input class. Supply a model, an approval handler, and an application function that performs the write.

```kotlin
import kotlinx.serialization.Serializable
import org.koaks.core.Agent
import org.koaks.core.agent
import org.koaks.ai.Model
import org.koaks.framework.ApprovalRequest

@Serializable
data class SaveDraft(val draftId: String, val title: String)

fun editor(
    llm: Model,
    confirm: suspend (ApprovalRequest<Unit>) -> Boolean,
    save: suspend (SaveDraft) -> String,
): Agent<Unit> = agent {
    model = llm
    instructions = "Save the requested title, then report the outcome."
    tools {
        tool<SaveDraft>("save_draft", "Save a draft title") { draft -> save(draft) }
    }
    permissions {
        requireApproval("save_draft")
        handler = confirm
    }
    limits { maxTurns = 4 }
}
```

For a custom argument decoder, declare an `org.koaks.framework.ToolDefinition`. Register it with `tools { tool(definition) }` for every turn, or call `turn.bindTool(definition)` in `onTurn.before` for selected turns.

A required approval without a handler is denied. Use `fail(message)` inside a tool for a known error that the model can handle. An unexpected exception stops execution because a write may have succeeded. Check `ExecutionResult.Failed.executedCallIds` and `unknownCallId` before retrying.

Set an explicit turn bound with `limits { maxTurns = 20 }`. `maxTotalTokens` limits the remaining output budget using reported usage and an optional `estimateInputTokens` function. With `strict = true`, missing estimates or usage stop the next call. See [ToolLoopTest](agent/src/test/kotlin/org/koaks/ToolLoopTest.kt) and [PoliciesTest](agent/src/test/kotlin/org/koaks/PoliciesTest.kt).
