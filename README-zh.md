# <img src="docs/assets/koaks-logo.svg" alt="Koaks 2.0" width="288">

[English](README.md) · [设计文档](docs/koaks-2.0-design.md) · [Apache 2.0](LICENSE)

Koaks 2.0 是面向服务端的 Kotlin/JVM Agent 框架。多个请求可以复用同一个 Agent，每次调用都有独立的执行上下文和事件流。

当前支持多轮模型调用、带类型的本地工具、审批、上下文与预算策略，以及内存会话。`ai-api` 内置 OpenAI Chat Completions、OpenAI Responses 和 Anthropic Messages 适配器。子 Agent 和持久化存储仍在设计阶段。

## 构建

使用 JDK 21 和仓库自带的 Gradle Wrapper。测试使用脚本模型和本地 HTTP 服务，无需 API Key。

```sh
./gradlew clean build
```

| 模块 | 职责 | 直接依赖的项目模块 |
| --- | --- | --- |
| [agent](agent) | `agent { }`、`run`、`stream` | framework、runtime |
| [runtime](runtime) | 执行 ID、事件顺序、会话归属和存储 | framework |
| [framework](framework) | Loop、执行上下文、插件 Hook、事件与结果 | ai-api |
| [ai-api](ai-api) | 模型接口、消息、流式事件、OpenAI 和 Anthropic 适配器 | 无 |

`:agent` 模块的 Maven 发布坐标为 `org.koaks:koaks`。

## 连接模型服务

独立调用模型时，在仓库内使用 `implementation(project(":ai-api"))`，发布后使用对应版本的 `org.koaks:ai-api`。使用 Agent 时只需依赖 `org.koaks:koaks`，它会传递引入 `ai-api`。

```kotlin
import org.koaks.ai.*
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

也可调用 `openai.chatCompletions(modelId)` 或 `org.koaks.ai.providers.Anthropic(key).messages(modelId)`。两个服务商都接受包含版本路径的 `baseUrl`，例如兼容服务的 `https://example.com/v1`。无密钥的本地服务可以使用 `OpenAI(null, baseUrl)`。Messages 默认输出上限是 4096 个 Token。请求与服务商都指定上限时取较小值。

示例只调用一次。服务端应用可以复用服务商实例，在关闭应用时调用 `close()`。传入的 JDK `HttpClient` 仍由应用关闭。需要进度和结果时使用 `llm.generate(request) { event -> … }`，也可以只收集一次 `llm.stream(request)` 并读取最后的 `ModelEvent.End`。先后调用这两个方法会发送两次请求。

### 思考强度

三个模型工厂都接受 `reasoningEffort`。例如，下面的模型默认使用中档，只有这次请求使用高档。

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

| 接口 | 请求字段 | Koaks 可传的 `ReasoningEffort` |
| --- | --- | --- |
| [OpenAI Chat Completions](https://developers.openai.com/api/docs/guides/reasoning) | `reasoning_effort` | `None`、`Minimal`、`Low`、`Medium`、`High`、`XHigh`、`Max` |
| [OpenAI Responses](https://developers.openai.com/api/docs/guides/reasoning) | `reasoning.effort` | 同上 |
| [Anthropic Messages](https://platform.claude.com/docs/en/build-with-claude/effort) | `output_config.effort` | `Low`、`Medium`、`High`、`XHigh`、`Max` |

`null` 继承模型配置。两处都留空时不发送强度字段。`None` 显式发送 `none`。各模型可用的档位不同，Koaks 不会自动降档。提高思考强度不会改变 `maxOutputTokens`，也不保证服务商返回可展示的推理摘要。

使用 Agent 时，可以在 `agent { }` 中设置 `reasoningEffort = ReasoningEffort.Medium`，再通过 `hooks { onModel { before { it.reasoningEffort = ReasoningEffort.High } } }` 调整当前请求。每轮都会重新应用 Agent 的默认值。

## 用本地模型运行一次问答

接入自己的 SDK 时，用 `eventModel` 发出内容事件，等整次调用确认结束后返回 `ModelFinish`。Koaks 负责组装完整消息和唯一终态。只使用模型接口时可以单独依赖 `ai-api`。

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
        emit(ModelEvent.TextEnd("t", text))
        ModelFinish(FinishReason.Stop)
    }

    agent { model = echo }.use { assistant ->
        val result = assistant.run("Hello, Koaks!")
        if (result is ExecutionResult.Completed) println(result.text)
    }
}
```

只要最终结果时调用 `run`。需要过程事件时，收集 `stream` 并从 `Execution.End` 读取结果。每次收集都会触发一次独立执行。[AgentTest](agent/src/test/kotlin/org/koaks/AgentTest.kt) 展示了如何给插件传入业务数据、隔离会话以及取消执行。

复用会话时，模型请求默认包含该会话已提交的全部历史。省略 `sessionId` 时，Koaks 跳过会话存储。

## 多模态输入与图片生成

`run` 和 `stream` 均可接收 `UserMessage`。下面按顺序发送提示、图片和 PDF。只使用模型时，把同一条消息传给 `ModelRequest(listOf(input))`。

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

`MediaSource.Inline` 接收字节数组或不含前缀的 Base64 字符串。`MediaSource.Url` 将 HTTP(S) 地址交给服务商。`MediaSource.FileId` 引用已上传到该服务的文件。Koaks 不会自动下载或上传文件。内存会话会保存附件，后续请求会重发保留的历史。

| 内容 | Chat Completions | Responses | Anthropic Messages |
| --- | --- | --- | --- |
| `ImageBlock` | URL、内联 | URL、内联、文件 ID | URL、内联、文件 ID |
| `FileBlock` | PDF 内联或文件 ID | [支持的文档](https://developers.openai.com/api/docs/guides/file-inputs)可用 URL、内联、文件 ID | [PDF 和纯文本](https://platform.claude.com/docs/en/build-with-claude/files)可内联或用文件 ID，PDF 也可用 URL |
| `AudioBlock` | WAV、MP3 内联 | [音频](https://developers.openai.com/api/docs/guides/audio-understanding)内联或文件 ID | 不支持 |
| `VideoBlock` | 兼容端点可显式启用 [video_url](https://docs.vllm.ai/en/stable/features/multimodal_inputs/) | 已上传视频的文件 ID，使用服务端 [video_read](https://developers.openai.com/api/docs/guides/tools-video-understanding) | 不支持 |

例如 `AudioBlock(MediaSource.Inline("audio/wav", wavBytes))` 或 `VideoBlock(MediaSource.FileId(videoId))`。只有明确支持视频扩展的网关才使用 `chatCompletions(modelId, videoUrl = true)`，此时可传 URL 或内联视频。内联非 PDF 文档建议提供带扩展名的文件名。

具体能力取决于模型和服务商。适配器无法表示输入时，直接调用模型会抛出 `UnsupportedModelInputException`，Agent 返回 `Failed("unsupported_input")`。如果服务商收到请求后拒绝该模型的输入，Agent 返回 `model_failed`。

### 用 Responses 生成图片

显式启用[图片生成工具](https://developers.openai.com/api/docs/guides/tools-image-generation)。`modelId` 选择支持该工具的主模型。`ImageGeneration(model = …)` 可以另外指定图片模型。默认由模型判断是否需要生成，`force = true` 会要求调用工具。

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

`ImageGeneration(partialImages = 2)` 请求两张预览图。流式调用时，按块 ID 用 `Image.End` 的成图替换 `Image.Preview`。用 Agent 时从 `ExecutionResult.Completed.images` 读取本次执行生成的图片，预览、输入和历史图片不计入结果。

## 工具调用与审批

模型可以在一轮内请求多个工具。Koaks 先校验整批调用 ID，按顺序执行获准的本地工具，再将模型消息和配对结果一起提交。下一轮模型读取这些结果，生成最终回答后结束执行。

使用带类型的工具时，在声明输入类的模块中启用 `kotlin("plugin.serialization")`。下面的例子由应用传入模型、审批处理器和实际保存草稿的函数。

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

需要自行解码参数时，用 `org.koaks.framework.ToolDefinition` 声明工具。通过 `tools { tool(definition) }` 注册后，每轮都可使用。若只想在特定轮次提供工具，可在 `onTurn.before` 中调用 `turn.bindTool(definition)`。

要求审批却未配置处理器时，工具调用会被拒绝。对于确定的业务错误，工具可调用 `fail(message)` 让模型继续处理。意外异常会终止执行，因为外部写入可能已经成功。重试前请核对 `ExecutionResult.Failed.executedCallIds` 和 `unknownCallId`。

可用 `limits { maxTurns = 20 }` 显式限制轮数。`maxTotalTokens` 根据已知用量和可选的 `estimateInputTokens` 函数收紧输出上限。设置 `strict = true` 后，缺少输入估算或历史用量时会停止下一次调用。示例见 [ToolLoopTest](agent/src/test/kotlin/org/koaks/ToolLoopTest.kt) 和 [PoliciesTest](agent/src/test/kotlin/org/koaks/PoliciesTest.kt)。
