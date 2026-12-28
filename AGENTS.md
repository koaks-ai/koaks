# Koaks 2.0 Development Guide

This guide applies to the entire repository. Koaks is a server-side Kotlin/JVM agent framework. Use JDK 21 and standard JVM source sets. You can use JDK APIs directly. Keep the build JVM-only and avoid adding multiplatform abstractions or compatibility layers for earlier Koaks APIs.

## Before making changes

- Read the [README](README.md) or its [Chinese edition](README-zh.md) for current usage, then inspect the relevant source and tests.
- The [design document](docs/koaks-2.0-design.md) describes the target architecture. Read the relevant section and [acceptance criteria](docs/koaks-2.0-design.md#%E5%AE%9E%E7%8E%B0%E4%B8%8E%E9%AA%8C%E6%94%B6) before implementing a feature. Some proposed APIs are still pending.
- The loop supports multi-turn execution, typed local tools, approvals, context and budget policies, and in-memory sessions. Subagents and persistent storage are planned.

## Module boundaries

| Module | Responsibilities | Direct project dependencies |
| --- | --- | --- |
| [agent](agent/src/main/kotlin/org/koaks) | Exposes `Agent`, `AgentScope`, and the `agent { }` DSL. Connects the loop to the runtime. Implement built-in plugins here. | `framework`, `runtime` |
| [runtime](runtime/src/main/kotlin/org/koaks/runtime) | `AgentRuntime` assigns execution IDs, coordinates session access, and orders events. `SessionStore` handles storage. | `framework` |
| [framework](framework/src/main/kotlin/org/koaks/framework) | `AgentLoop` drives execution. This module defines the contracts for contexts, hooks, events, and results. | `ai-api` |
| [ai-api](ai-api/src/main/kotlin/org/koaks/ai) | Defines the standalone `Model` interface, messages, content blocks, and model event streams. Includes OpenAI and Anthropic adapters in `org.koaks.ai.providers`. | None in production. Integration tests use `agent`. |
| [examples](examples/src/main/kotlin/examples) | Runnable JVM examples. Excluded from Maven publishing. | `agent` |

The Gradle entry module is `:agent`. It publishes as `org.koaks:koaks` and exposes its public API in the `org.koaks` package.

## Design conventions

- **Keep one execution loop.** The runtime supplies `history`, `commit`, and `emit` callbacks to `AgentLoop.execute()`. The framework decides when to invoke them. Keep it independent of storage implementations, network clients, and tenant-specific logic.
- **Implement policies through hooks.** Expose common capabilities directly in the DSL so callers can use them without installing plugins themselves. A plugin declares its input as `Plugin<I>`. The DSL uses a selector of type `(C) -> I` to extract that input from the application's context.
- **Keep agents stateless.** `AgentContext.execution` provides a read-only snapshot of the current stage. `AgentContext.external` carries caller-supplied data. Keep requests, permissions, messages, and counters local to each execution. Never cache them on shared agent or plugin instances.
- **Use consistent names.** Call an agent with `run()`. A complete invocation is an `Execution`, with `executionId`, `ExecutionResult`, and `onExecution`. One loop iteration is a `Turn`, with `onTurn` and `completedTurns`.

## Execution and sessions

- `stream()` returns a cold flow. Each collection starts a new execution. `run()` collects once and returns the result from `ExecutionEnd`. When a caller needs both progress and the final result, handle both in the same collection to avoid duplicate execution.
- `Model.generate()` consumes `Model.stream()`. Each model stream must end with exactly one `ModelEvent.End`. Only expose content intended for display. Keep credentials, raw protocol frames, and private reasoning out of public events.
- `onAgent` uses `created` and `closed` for the instance lifecycle. For `onExecution`, `onTurn`, `onModel`, and `onTool`, invoke `before` callbacks in registration order. Invoke `after` callbacks in reverse order for entered blocks only. Propagate cancellation and exceptions from collectors.
- Isolate sessions by `SessionKey(owner, agentId, sessionId)`. The owner identifies both tenant and user. Skip root session storage when the caller omits `sessionId`. If another execution holds the same session in this runtime, return `session_busy`. Only the execution that acquired the session may release it.
- Dispatch local tools only after the complete model stream and all call IDs have been validated. Freeze bindings per turn, validate arguments before approval, and preserve call order. Never replay writes automatically.
- Commit the assistant message and paired tool results in one atomic append against the expected version. Update history and `completedTurns` only after the commit succeeds. Without a session, update only the execution's working copy.

## Development and verification

Place production code in each module's `src/main/kotlin` and tests in `src/test/kotlin`. Follow the official Kotlin coding conventions. Keep dependency versions in [gradle/libs.versions.toml](gradle/libs.versions.toml) and shared build settings in [build.gradle.kts](build.gradle.kts).

Run the Gradle wrapper from the repository root. Choose commands based on the scope of the change.

```sh
./gradlew :framework:test
./gradlew :agent:test --tests org.koaks.AgentTest
./gradlew test
./gradlew build
```

Tests use Kotlin Test and JUnit 5. Prefer scripted models to verify event ordering, failures, and cancellation without provider credentials. When changing session logic, cover tenant isolation, concurrent access, and version conflicts. See [AgentLoopTest](framework/src/test/kotlin/org/koaks/framework/AgentLoopTest.kt) and [AgentTest](agent/src/test/kotlin/org/koaks/AgentTest.kt).

Keep [README.md](README.md) and [README-zh.md](README-zh.md) in sync when public usage changes. Update the design document when architectural decisions or execution contracts change. Preserve unrelated changes and untracked files in the workspace.
