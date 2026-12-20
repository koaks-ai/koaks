# <img src="docs/assets/koaks-logo.svg" alt="Koaks 2.0" width="288">

[中文](README-zh.md) · [Design document](docs/koaks-2.0-design.md) · [Apache 2.0](LICENSE)

Koaks 2.0 is a Kotlin/JVM framework for server-side agents. An agent definition is reusable. Each request gets its own execution context and event stream.

The loop supports multiple model turns, typed local tools, approvals, context and budget policies, and in-memory sessions. Provider adapters, subagents, and persistent storage are planned.

## Build

Use JDK 21 and the Gradle wrapper. The tests use local models and require no API keys.

```sh
./gradlew clean build
```

| Module | Responsibility | Direct project dependencies |
| --- | --- | --- |
| [agent](agent) | `agent { }`, `run`, `stream` | framework, runtime |
| [runtime](runtime) | Execution IDs, ordered events, session ownership, storage | framework |
| [framework](framework) | Loop, execution context, plugin hooks, events and results | ai-api |
| [ai-api](ai-api) | Standalone model interface, messages and streaming | None |

The `:agent` module publishes as `org.koaks:koaks`.

## Try a local model

```kotlin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.koaks.*
import org.koaks.ai.*
import org.koaks.framework.ExecutionResult

fun main() = runBlocking {
    val echo = object : Model {
        override val ref = ModelRef("local", "echo", "test")

        override fun stream(request: ModelRequest) = flow {
            val text = (request.messages.last() as UserMessage).text
            emit(ModelEvent.TextStart("t"))
            emit(ModelEvent.TextEnd("t", text))
            emit(ModelEvent.End(ModelResponse(AssistantMessage(text), FinishReason.Stop)))
        }
    }

    agent { model = echo }.use { assistant ->
        val result = assistant.run("Hello, Koaks!")
        if (result is ExecutionResult.Completed) println(result.text)
    }
}
```

Use `run` for the final result or collect `stream` for the events and final `Execution.End`. Each collection starts a new execution. See [AgentTest](agent/src/test/kotlin/org/koaks/AgentTest.kt) for typed plugin inputs, session isolation and cancellation.

When you reuse a session, model requests include its full committed history by default. Omit `sessionId` to skip session storage.

## Tool calls and approvals

A model can request several tools in one turn. Koaks validates the entire batch of call IDs, executes authorized local calls in order, and commits the assistant message and paired results together. The next turn sees those results. A final answer ends the execution.

For typed tools, apply `kotlin("plugin.serialization")` in the module that declares the input class. Supply a model, an approval handler, and an application function that performs the write.

```kotlin
import kotlinx.serialization.Serializable
import org.koaks.Agent
import org.koaks.agent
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

The DSL defaults to 20 turns. `maxTotalTokens` limits the remaining output budget using reported usage and an optional `estimateInputTokens` function. With `strict = true`, missing estimates or usage stop the next call. See [ToolLoopTest](agent/src/test/kotlin/org/koaks/ToolLoopTest.kt) and [PoliciesTest](agent/src/test/kotlin/org/koaks/PoliciesTest.kt).
