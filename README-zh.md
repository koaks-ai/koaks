# <img src="docs/assets/koaks-logo.svg" alt="Koaks 2.0" width="288">

[English](README.md) · [设计文档](docs/koaks-2.0-design.md) · [Apache 2.0](LICENSE)

Koaks 2.0 是面向服务端的 Kotlin/JVM Agent 框架。多个请求可以复用同一个 Agent，每次调用都有独立的执行上下文和事件流。

当前支持多轮模型调用、带类型的本地工具、审批、上下文与预算策略，以及内存会话。服务商适配器、子 Agent 和持久化存储仍在设计阶段。

## 构建

使用 JDK 21 和仓库自带的 Gradle Wrapper。测试使用本地模型，无需 API Key。

```sh
./gradlew clean build
```

| 模块 | 职责 | 直接依赖的项目模块 |
| --- | --- | --- |
| [agent](agent) | `agent { }`、`run`、`stream` | framework、runtime |
| [runtime](runtime) | 执行 ID、事件顺序、会话归属和存储 | framework |
| [framework](framework) | Loop、执行上下文、插件 Hook、事件与结果 | ai-api |
| [ai-api](ai-api) | 可独立使用的模型接口、消息和流式响应 | 无 |

`:agent` 模块的 Maven 发布坐标为 `org.koaks:koaks`。

## 用本地模型运行一次问答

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

只要最终结果时调用 `run`。需要过程事件时，收集 `stream` 并从 `Execution.End` 读取结果。每次收集都会触发一次独立执行。[AgentTest](agent/src/test/kotlin/org/koaks/AgentTest.kt) 展示了如何给插件传入业务数据、隔离会话以及取消执行。

复用会话时，模型请求默认包含该会话已提交的全部历史。省略 `sessionId` 时，Koaks 跳过会话存储。

## 工具调用与审批

模型可以在一轮内请求多个工具。Koaks 先校验整批调用 ID，按顺序执行获准的本地工具，再将模型消息和配对结果一起提交。下一轮模型读取这些结果，生成最终回答后结束执行。

使用带类型的工具时，在声明输入类的模块中启用 `kotlin("plugin.serialization")`。下面的例子由应用传入模型、审批处理器和实际保存草稿的函数。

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

需要自行解码参数时，用 `org.koaks.framework.ToolDefinition` 声明工具。通过 `tools { tool(definition) }` 注册后，每轮都可使用。若只想在特定轮次提供工具，可在 `onTurn.before` 中调用 `turn.bindTool(definition)`。

要求审批却未配置处理器时，工具调用会被拒绝。对于确定的业务错误，工具可调用 `fail(message)` 让模型继续处理。意外异常会终止执行，因为外部写入可能已经成功。重试前请核对 `ExecutionResult.Failed.executedCallIds` 和 `unknownCallId`。

DSL 默认最多执行 20 轮。`maxTotalTokens` 根据已知用量和可选的 `estimateInputTokens` 函数收紧输出上限。设置 `strict = true` 后，缺少输入估算或历史用量时会停止下一次调用。示例见 [ToolLoopTest](agent/src/test/kotlin/org/koaks/ToolLoopTest.kt) 和 [PoliciesTest](agent/src/test/kotlin/org/koaks/PoliciesTest.kt)。
