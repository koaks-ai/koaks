# <img src="docs/assets/koaks-logo.svg" alt="Koaks 2.0" width="288">

[English](README.md) · [设计文档](docs/koaks-2.0-design.md) · [Apache 2.0](LICENSE)

Koaks 2.0 是面向服务端的 Kotlin/JVM Agent 框架。多个请求可以复用同一个 Agent，每次调用都有独立的执行上下文和事件流。

当前支持多轮模型调用、带类型的本地工具、上下文与预算策略，以及内存会话。`ai-api` 内置 OpenAI Chat Completions、OpenAI Responses 和 Anthropic Messages 适配器。子 Agent 和持久化存储仍在设计阶段。

## 构建

使用 JDK 21 和仓库自带的 Gradle Wrapper。默认测试使用脚本模型和本地 HTTP 服务，无需 API Key。

```sh
./gradlew clean build
```

| 模块 | 职责 | 直接依赖的项目模块 |
| --- | --- | --- |
| [agent](agent) | `agent { }`、`run`、`stream` | common、framework、runtime |
| [runtime](runtime) | 执行 ID、事件顺序、会话归属和存储 | common、framework |
| [framework](framework) | Loop、执行上下文、插件 Hook、事件与结果 | common、ai-api |
| [ai-api](ai-api) | 模型接口、消息、流式事件、OpenAI 和 Anthropic 适配器 | common |
| [common](common) | `IdGenerator`、`@KoaksDSL` 和 `@ExperimentalKoaksApi` | 无 |

`:agent` 模块的 Maven 发布坐标为 `org.koaks:koaks`。

## 快速上手

[QuickStart.kt](examples/src/main/kotlin/examples/QuickStart.kt) 用 `agent { }` 定义一个天气助手，回答「杭州现在天气怎么样？」。模型调用 `get_weather` 工具，从 [Open-Meteo](https://open-meteo.com/en/docs) 查询气温、降水量和风速。示例只收集一次 `assistant.stream(...)`，按顺序打印从 `ExecutionStart` 到 `ExecutionEnd` 的每条事件和最终回答。

可以直接在 `QuickStart.kt` 顶部填写 `API_KEY`、`BASE_URL` 和 `MODEL_ID`。请勿提交真实密钥。留空 `API_KEY` 时，示例读取 Git 忽略的 `examples/local.properties`，格式见[配置模板](examples/local.properties.example)。选择支持工具调用的 OpenAI Responses 兼容模型。运行示例会调用真实模型，可能产生费用。

在仓库根目录运行以下命令。

```sh
./gradlew -q :examples:run
```

## 连接模型服务

独立调用模型时，在仓库内使用 `implementation(project(":ai-api"))`，发布后使用对应版本的 `org.koaks:ai-api`。使用 Agent 时只需依赖 `org.koaks:koaks`，它会传递引入 `ai-api`。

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

也可调用 `openai.chatCompletions(modelId)` 或 `org.koaks.ai.providers.Anthropic(key).messages(modelId)`。两个客户端都接受包含版本路径的 `baseUrl`，例如兼容服务的 `https://example.com/v1`。无密钥的本地服务可以使用 `OpenAI(null, baseUrl)`。用 `providerId` 指定公开的服务商标识，例如 `OpenAI(key, baseUrl, providerId = "team-gateway")`。

[`Model.generate`](ai-api/src/main/kotlin/org/koaks/ai/Model.kt) 是接口的默认方法。它只收集一次 `stream()`，返回最后一个 `ModelEvent.End` 中的响应。需要同时观察增量时，使用 `llm.generate(request) { event -> … }`。需要观察包括终态在内的每个事件时，直接收集 `llm.stream(request)`。先后调用这两个方法会发送两次请求。

服务端应用可以复用服务商实例，在关闭应用时调用 `close()`。传入的 JDK `HttpClient` 仍由应用关闭。

### 配置单个模型

宿主应用管理服务商、凭证、模型列表和用户选择。每个模型工厂都支持可选的配置块。在 `agent { }` 中可以直接写 `model = client.responses(modelId)`，也可以复用已经配置好的模型。输出上限只在 `ModelLimits` 中声明一次。以下容量和能力仅作示例。

```kotlin
import org.koaks.ai.*
import org.koaks.ai.providers.OpenAI

fun configure(client: OpenAI, modelId: String): Model = client.responses(modelId) {
    limits = ModelLimits(contextWindow = 128_000, maxInputTokens = 120_000, maxOutputTokens = 16_384)
    capabilities = ModelCapabilities(
        input = setOf(Modality.Text, Modality.Image),
        output = setOf(Modality.Text),
        reasoningEfforts = setOf(ReasoningEffort.Medium, ReasoningEffort.High),
    )
    reasoningEffort = ReasoningEffort.Medium
}
```

通过 [`model.info`](ai-api/src/main/kotlin/org/koaks/ai/ModelInfo.kt) 读取标识、容量和能力。未知容量为 `null`，空集合表示未声明这一类能力。声明输入类型或思考等级后，Koaks 在生成前检查请求。输出类型供调用方选择模型，图片生成仍需单独启用。

上例的模型最多输出 16384 个 Token。单次请求的实际额度还受最终的 `ModelRequest.maxOutputTokens` 和剩余执行预算约束。调用 `model.prepare(request)` 可在不发送请求的情况下查看模型解析后的参数。

模型和请求都未指定上限时，Chat Completions 和 Responses 省略输出限制字段。Anthropic [Messages](https://platform.claude.com/docs/en/api/messages/create) 需要 `max_tokens`，请通过模型限制、请求或预算策略提供。缺少有效上限时，Koaks 在发送前报告 `UnsupportedModelInputException`。

Agent 的 Hook 通过 `call.context.execution.model.limits.contextWindow` 读取窗口。`onModel.before` 中的 `call.request` 是当前候选请求。内置预算策略在所有自定义 Hook 改写完请求后估算输入。检查通过后，`onModel.after` 可从 `call.context.execution.request` 读取实际发送的快照。

### 思考强度

在模型配置块中设置默认强度，通过 `ModelRequest` 覆盖单次请求。下面的模型默认使用中档，只有这次请求使用高档。

```kotlin
import org.koaks.ai.*
import org.koaks.ai.providers.OpenAI

suspend fun analyze(client: OpenAI, modelId: String, question: String): ModelResponse {
    val model = client.responses(modelId) { reasoningEffort = ReasoningEffort.Medium }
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

在 `agent { }` 中，可以用 `copy` 替换本次模型请求。[库存示例](examples/src/main/kotlin/examples/AgentEvents.kt) 仅在第一轮选择工具时提高思考强度。

```kotlin
hooks {
    onModel {
        before { call ->
            val execution = call.context.execution
            if (execution.turn == 1 && ReasoningEffort.High in execution.model.capabilities.reasoningEfforts) {
                call.request = call.request.copy(reasoningEffort = ReasoningEffort.High)
            }
        }
    }
}
```

每个 `before` 正常返回后，下一个 Hook 直接接收它留下的请求。可以替换消息、指令和生成参数。思考强度设为 `null` 时，最终解析会恢复模型默认值。插件作者负责保持工具声明与本轮绑定一致。临时改写不进入会话历史，每轮都重新组装请求。

普通 Hook 对同一个参数的最后一次赋值生效。[请求 Hook 示例](examples/src/main/kotlin/examples/RequestHooks.kt) 先设置 512，再设置 2048。扣除输入后预算剩余 1024，模型上限为 16384，最终发送 1024。运行 `./gradlew -q :examples:runRequestHooks` 即可离线查看每一步的输出上限。

加上 `--args=--truncated` 可模拟模型达到输出上限。`onModel.after` 和 `ModelEnd` 采用相同的状态映射，截断为 `Incomplete`，模型报错为 `Failed`。示例也展示了 `onAgent` 的初始化和清理。实例关闭或后续块初始化失败时，已成功初始化的块按逆序清理。

## 用本地模型运行一次问答

接入自己的 SDK 时，用 `eventModel` 发出标准化的 `ModelEvent.Content`，等整次调用确认结束后返回 `ModelFinish`。每次收集都有独立的 [ResponseFold](ai-api/src/main/kotlin/org/koaks/ai/ResponseFold.kt)，负责累积文本和公开推理摘要、收集工具调用并组装 `AssistantMessage`。适配器只需实现流式调用。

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

[ModelEvent](ai-api/src/main/kotlin/org/koaks/ai/ModelEvent.kt) 使用扁平命名，例如 `ModelEvent.TextStart`、`ModelEvent.TextDelta` 和 `ModelEvent.TextEnd`。内容事件都实现 `ModelEvent.Content`。`endText(id)` 和 `endReasoning(id)` 使用已累积的增量分别发出 `ModelEvent.TextEnd` 和 `ModelEvent.ReasoningEnd`。服务商提供最终全文时，传入第二个参数即可覆盖增量。

有参数分片时，每条 `ModelEvent.ToolCallDelta(callId, fragment, executor)` 都要带上与 `ModelEvent.ToolCallStart` 一致的执行方。只有完整调用时，直接发 `ModelEvent.ToolCallEnd(call)`，`ai-api` 自动补齐 `ModelEvent.ToolCallStart`。返回 `ModelFinish` 后，`eventModel` 发出唯一的 `ModelEvent.End(response)`。示例见 [ScriptedInventory.kt](examples/src/main/kotlin/examples/ScriptedInventory.kt)。

只要最终结果时调用 `run`。需要过程事件时，收集 `stream` 并从 `ExecutionEnd` 读取结果。每次收集都会触发一次独立执行。[AgentTest](agent/src/test/kotlin/org/koaks/AgentTest.kt) 展示了如何给插件传入业务数据、隔离会话以及取消执行。

复用会话时，模型请求默认包含该会话已提交的全部历史。省略 `sessionId` 时，Koaks 跳过会话存储。

在 `onTurn.before` 中，`turn.dropHistory(count)` 从本次执行加载的原始历史开头跳过指定条数，保留部分须从用户消息开始。最后一次设置生效，传 `0` 恢复全部历史。

通过 `execution.input` 读取本次执行的原始用户消息。只需要文本时，使用 `execution.input.text` 按顺序拼接所有文本块。消息仅含附件时返回空字符串。

## 观察 Agent 执行

[事件打印器](examples/src/main/kotlin/examples/AgentEventPrinter.kt) 按轮次分隔输出，依次显示序号、累计耗时、轮次、事件名和内容。`—` 表示执行级事件，`T1` 和 `T2` 标识轮次。每个文本和工具参数分片单独打印，模型调用和执行结束时列出 Token 用量。

真实模型只会触发本次执行涉及的事件。要一次查看全部 25 类 Agent 事件，运行下面的离线[库存示例](examples/src/main/kotlin/examples/AgentEvents.kt)。它使用脚本模型与示例图片文件 ID。Koaks 实际执行库存工具、裁剪历史并提交会话。无需 API Key。

```sh
./gradlew -q :examples:runAgentEvents --args=--scripted
```

省略 `--scripted` 会使用 QuickStart 配置的真实模型查询示例商品 K-21 的库存。模型请求可能计费。

```sh
./gradlew -q :examples:runAgentEvents
```

加上 `--show-model` 可以在同一次收集中对照模型与 Agent 两层事件。带 `↳` 的行显示模型事件，带序号的行显示 Agent 事件。加上 `--show-hooks` 还可以查看带 `•` 标记的 Hook 回调。

```sh
./gradlew -q :examples:runAgentEvents --args="--scripted --show-model --show-hooks"
```

在 `onTool.before` 和 `onTool.after` 中，通过 `hook.call.name` 和 `hook.call.callId` 读取工具名和调用 ID。在 `onModel.after` 中，`hook.response?.usage` 表示本次模型调用的用量，可能为空。整次执行的累计用量从 `hook.context.execution.usage` 读取。

一次收集可以同时观察模型、上下文和工具调用。按 `event.payload` 匹配[公开事件](framework/src/main/kotlin/org/koaks/framework/AgentEvent.kt)。例如，模型层的 `ModelEvent.TextDelta` 在 Agent 层对应 `TextDelta`，本地工具的 `ModelEvent.ToolCallStart` 对应 `ToolInputStart`。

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
            is ToolStart -> println("Running ${part.name}")
            is ToolEnd -> println("${part.name} ${part.status}")
            is ExecutionEnd -> result = part.result
            else -> Unit
        }
    }
    return checkNotNull(result)
}
```

**`ToolInputDelta.delta` 默认包含本地工具的原始参数片段。** 参数校验或模型截断前就可能收到片段。应用按 `executionId`、`turn` 和 `callId` 关联片段，写入日志或转发给客户端前应脱敏。`ToolInputEnd` 仅表示参数流结束。执行以 `ToolStart` 为准，跳过的调用直接发出 `ToolEnd(Skipped)`。服务商托管工具的参数和工具返回值不会作为本地工具事件发送。

在 `before` 回调或工具中，通过 `events.progress("Indexing", 1, 3)` 报告整次执行的进度，通过 `events.emitCustom("index.ready", JsonPrimitive(42))` 发送自定义 JSON。工具内的 `progress("Reading")` 只报告当前调用的进度。`ContextInjected` 与 `ContextTrimmed` 仅报告本轮采用的上下文元数据。详见[事件契约](docs/koaks-2.0-design.md#公开事件契约)。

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

例如 `AudioBlock(MediaSource.Inline("audio/wav", wavBytes))` 或 `VideoBlock(MediaSource.FileId(videoId))`。只有明确支持视频扩展的网关才使用 `chatCompletions(modelId) { videoUrl = true }`，此时可传 URL 或内联视频。内联非 PDF 文档建议提供带扩展名的文件名。

具体能力取决于模型和服务商。适配器无法表示输入时，直接调用模型会抛出 `UnsupportedModelInputException`，Agent 返回 `Failed("unsupported_input")`。如果服务商收到请求后拒绝该模型的输入，Agent 返回 `model_failed`。

### 用 Responses 生成图片

显式启用[图片生成工具](https://developers.openai.com/api/docs/guides/tools-image-generation)。`modelId` 选择支持该工具的主模型。`ImageGeneration(model = …)` 可以另外指定图片模型。默认由模型判断是否需要生成，`force = true` 会要求调用工具。

```kotlin
import org.koaks.ai.*
import org.koaks.ai.providers.ImageGeneration
import org.koaks.ai.providers.OpenAI

suspend fun draw(client: OpenAI, modelId: String): List<ByteArray> {
    val model = client.responses(modelId) { imageGeneration = ImageGeneration(force = true) }
    val request = ModelRequest(listOf(UserMessage("Draw a small wooden cabin in the snow.")))
    val response = model.generate(request)
    check(response.finish == FinishReason.Stop)
    return response.message.images.map { it.bytes() }
}
```

`ImageGeneration(partialImages = 2)` 请求两张预览图。流式调用时，按块 ID 用 `ImageEnd` 的成图替换 `ImagePreview`。用 Agent 时从 `ExecutionResult.Completed.images` 读取本次执行生成的图片，预览、输入和历史图片不计入结果。

## 工具调用

模型可以在一轮内请求多个工具。Koaks 先校验整批调用 ID，再逐个查找本地工具并解码参数。参数有效时，依次执行工具 Hook 和工具本身，最后将模型消息和配对结果一起提交。下一轮模型读取这些结果，生成最终回答后结束执行。

使用带类型的工具时，在声明输入类的模块中启用 `kotlin("plugin.serialization")`。下面的例子由应用传入模型和实际保存草稿的函数。请只绑定应用允许模型调用的工具。参数合法且 `onTool.before` 正常返回后，工具会直接执行。

```kotlin
import kotlinx.serialization.Serializable
import org.koaks.core.Agent
import org.koaks.core.agent
import org.koaks.ai.Model

@Serializable
data class SaveDraft(val draftId: String, val title: String)

fun editor(
    llm: Model,
    save: suspend (SaveDraft) -> String,
): Agent<Unit> = agent {
    model = llm
    instructions = "Save the requested title, then report the outcome."
    tools {
        tool<SaveDraft>("save_draft", "Save a draft title") { draft -> save(draft) }
    }
    limits { maxTurns = 4 }
}
```

需要自行解码参数时，用 `org.koaks.framework.ToolDefinition` 声明工具。通过 `tools { tool(definition) }` 注册后，每轮都可使用。若只想在特定轮次提供工具，可在 `onTurn.before` 中调用 `turn.bindTool(definition)`。

工具不存在或参数无效时，框架跳过工具 Hook，发出 `ToolEnd(Skipped)` 并回填配对的错误结果。对于确定的业务错误，工具可调用 `fail(message)` 让模型继续处理。意外异常会终止执行，因为外部写入可能已经成功。重试前请核对 `ExecutionResult.Failed.executedCallIds` 和 `unknownCallId`。

可用 `limits { maxTurns = 20 }` 显式限制轮数。`maxTotalTokens` 根据已知用量和可选的 `estimateInputTokens` 函数收紧输出上限。设置 `strict = true` 后，缺少输入估算或历史用量时会停止下一次调用。示例见 [ToolLoopTest](agent/src/test/kotlin/org/koaks/ToolLoopTest.kt) 和 [PoliciesTest](agent/src/test/kotlin/org/koaks/PoliciesTest.kt)。
