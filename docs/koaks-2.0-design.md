# Koaks 2.0 设计文档

**定位**　面向服务端的 Kotlin Agent 框架。Koaks 2.0 当前只支持 JVM。支持 Kotlin Multiplatform（KMP）是长期愿景，相关设计与实现留待以后评估。

**设计决策**　Agent 无状态，可在请求之间共享。每次调用都有独立的执行上下文（`ExecutionContext`）。Runtime 管理跨请求的根会话和仅在本次根执行内有效的临时子会话。框架只维护一个 Loop，用户通过 DSL 声明能力，扩展作者通过插件实现能力。

**文档状态**　2.0 的目标设计。文中的 Kotlin 片段描述拟议接口，省略导入和业务依赖。2.0 全面重构，不保留旧 API 兼容层。示例参数、默认上限与首版交付顺序是实现建议。

**当前实现**　单个执行支持多轮模型调用、本地工具、动态指令、轮数和 Token 限制。五组 Hook 已接入。`ai-api` 内置 Chat Completions、Responses 和 Messages 适配器，见 [README](../README-zh.md)。文件型 Skill、子 Agent 执行树和外部持久化属于后续工作。

[使用方式](#使用方式) · [架构](#架构) · [状态与隔离](#状态与隔离) · [执行循环](#执行循环) · [模型协议](#模型协议) · [事件与结果](#事件与结果) · [插件与 Hook](#插件与-hook) · [子 Agent](#子-agent) · [存储与恢复](#存储与恢复) · [实现与验收](#实现与验收)

## 使用方式

### 一次问答

```kotlin
val assistant = agent { model = llm }
val answer = assistant.run("给这篇周报起一个标题")
```

`llm` 是已经创建的模型客户端。不需要业务上下文时，`agent { }` 推导为 `Agent<Unit>`，调用时可以省略 `external`。根调用未传 `sessionId` 时不保留跨请求历史，仍可在本次执行中[追问子 Agent](#临时子会话与连续追问)。

### 一个 Agent 服务多个租户

应用启动时创建一次草稿助手。模型客户端和草稿服务可以共享，每个请求的身份由应用认证后传入。示例中的 `drafts`、`llm` 和 `store` 均由应用提供。

```kotlin
data class UserContext(
    val tenantId: String,
    val userId: String,
    val language: String
)

@Serializable
data class SaveDraft(val draftId: String, val title: String)

val runtime = AgentRuntime(store = store)

val editor = agent<UserContext>(runtime = runtime) {
    id = "draft-editor"
    model = llm
    sessionScope { user -> SessionOwner(user.tenantId, user.userId) }

    instructions {
        +"帮助用户整理周报。保存成功后告知用户。"
        dynamic { "请使用 ${context.external.language} 回答。" }
    }

    tools {
        tool("list_drafts", "列出我的草稿") {
            drafts.list(context.external.tenantId, context.external.userId)
        }

        tool<SaveDraft>("save_draft", "保存指定草稿的标题") { draft ->
            val user = context.external
            drafts.saveTitle(user.tenantId, user.userId, draft)
        }
    }

    limits {
        maxTurns = 4
        maxTotalTokens = 32_000
    }
}
```

工具声明包含输入类型和执行逻辑。本轮绑定的本地工具在参数校验通过且 `onTool.before` 正常返回后直接执行。应用应按业务场景选择要绑定的工具，草稿服务在写入时仍需检查资源归属。

每条请求只传输入、本次用户和会话标识。模型只能提供 `draftId` 和 `title`，不能指定租户或操作人。

```kotlin
suspend fun handle(
    user: UserContext,
    chatId: String,
    input: String
): ExecutionResult = editor.run(input, external = user, sessionId = chatId)
```

同一个 `editor` 可以并发处理多条请求。租户 A 和租户 B 即使都传入 `chatId = "weekly"`，也会读写各自的历史。用户在另一个窗口开启新对话时只需换一个 `chatId`。

### 公共调用接口

```kotlin
enum class EventScope { SELF, TREE }

interface Agent<C : Any> : AutoCloseable {
    suspend fun run(
        input: String,
        external: C,
        sessionId: String? = null
    ): ExecutionResult

    fun stream(
        input: String,
        external: C,
        sessionId: String? = null,
        scope: EventScope = EventScope.SELF
    ): Flow<AgentEvent>
}

fun Agent<Unit>.stream(
    input: String,
    sessionId: String? = null,
    scope: EventScope = EventScope.SELF
): Flow<AgentEvent> = stream(input, Unit, sessionId, scope)
```

- **输入内容**既可传字符串，也可传带附件的 `UserMessage`。字符串入口包装一个文本块，再走同一条执行路径。
- **只取结果**时调用 `run`。它在内部收集一次默认范围的 `stream`，返回根执行的 `ExecutionResult`。
- **需要实时事件**时调用 `stream`。默认的 `SELF` 只交付本次根执行的事件，包括它发起委托的工具事件。参见[流式消费示例](#调用者只匹配一个载荷)。
- **需要观察子任务**时传入 `scope = EventScope.TREE`，在同一次收集中接收根执行和所有后代的公开事件。观察范围只影响事件交付，不影响实际执行和计费。参见[子 Agent](#子-agent)。
- `Agent<Unit>` 有省略 `external` 的便捷重载。需要复用会话的宿主可封装 `agent.session(...)`，只绑定参数并委托给 `run` 和 `stream`。首版不要求用户创建 Session 对象。

两个入口共用一个 Loop。`stream` 返回[冷流](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines.flow/flow.html)，每次收集都会启动一次独立的执行。收集后再调用 `run`，或对同一条流分别调用 `collect` 和 `last`，都可能重复执行写工具。需要多个观察者时，由宿主分发同一次收集产生的事件。

### AgentContext

**`AgentContext` 只有两个入口。** `execution` 提供本次运行的只读信息，`external` 提供调用者传入的类型化业务数据。Runtime 为每次执行单独维护状态，动态指令、工具和运行期 Hook 通过 `context` 获取当前阶段的视图。

```kotlin
data class ExecutionRef(
    val agentId: String,
    val executionId: String,
    val sessionId: String? = null,
    val parent: ParentExecution? = null
)

data class ParentExecution(
    val executionId: String,
    val turn: Int,
    val callId: String
)

interface AgentContext<out C : Any> {
    val execution: ExecutionContext
    val external: C
}

interface ExecutionContext {
    val ref: ExecutionRef
    val agent: AgentInfo

    val input: UserMessage
    val messages: List<Message>
    val model: ModelInfo
    val request: ModelRequest?

    val turn: Int?
    val completedTurns: Int
    val usage: Usage?
    val usageComplete: Boolean
}
```

| 需要了解什么 | 从哪里读 | 语义 |
| --- | --- | --- |
| 谁在执行 | `execution.agent`、`execution.model` | Agent 元信息和当前模型的只读 `ModelInfo`。通过 `model.ref`、`model.limits`、`model.capabilities` 获取标识、容量和能力，不暴露客户端或密钥 |
| 哪次调用 | `execution.ref.executionId` | 每次执行都有独立的标识，追问时重新分配 |
| 哪段对话 | `execution.ref.sessionId` | 根执行可为空。子执行使用 Runtime 分配或校验过的临时子会话 ID，追问时保持不变 |
| 谁发起委托 | `execution.ref.parent` | 根执行为空。子执行记录直接父执行的 ID、父轮次和工具调用 ID |
| 本次输入 | `execution.input` | 原始用户消息保留文本块和附件的顺序。通过 `execution.input.text` 读取拼接后的文本，纯附件输入返回空字符串 |
| 已加载的对话 | `execution.messages` | 本次加载的历史、本次用户输入和本次执行中各轮已提交的消息。保留调用与结果的配对 |
| 本轮发送了什么 | `execution.request` | 本轮通过检查后冻结的统一请求，包含 `instructions`、`messages`、`tools` 和输出上限。本轮尚未放行或已退出时为空 |
| 执行进度 | `execution.turn`、`execution.completedTurns`、`execution.usage` | `turn` 表示当前轮次，从 1 开始，在 `onTurn` 范围外为空。`completedTurns` 从 0 开始，只统计本次执行已成功提交的轮次。累计用量按模型调用结算，尚无数据时为空 |
| 应用提供了什么 | `context.external` | 应用回调拿到原始类型 `C`，可复用插件拿到 [DSL 选出的输入](#插件如何复用-hook) |

### 对话、模型请求和历史

复用会话时，Runtime 加载该会话已提交的全部历史。Loop 将本次输入接在历史之后，默认把全部消息加入模型请求。自定义插件可在 `onTurn.before` 中调用 `turn.dropHistory(count, reason)`。每次都从本次执行加载的原始历史开头计算跳过的消息数，保留部分必须从用户消息开始，不能拆开工具调用和结果，也不能跳过本次执行的新消息。

同一轮内，最后一次调用同时决定裁剪数量和原因。例如[库存示例](../examples/src/main/kotlin/examples/AgentEvents.kt)的历史有两组问答。第一个 Hook 跳过 4 条，第二个 Hook 针对同一商品改为跳过 2 条，模型最终看到最近一组问答。调用 `dropHistory(0)` 可恢复全部历史。裁剪和 `turn.addContext` 都只影响本轮请求，`execution.messages` 与会话存储保持原样。

每次进入回调时，`execution` 提供当前阶段的只读快照。Loop 可以复用不可变消息和列表结构。后续提交不得改变已交给回调的快照，读取属性也不会触发 I/O。协议私有续接数据由适配器管理。`external` 保留调用者提供的对象引用，宿主负责确保共享对象可安全并发使用。

| 阶段 | 可读信息与允许的操作 |
| --- | --- |
| `onAgent` | 只有 `AgentInfo`。创建和关闭实例时没有正在执行的请求上下文 |
| `onExecution.before` | 已有身份、`executionId` 与输入。历史尚未加载，`messages` 仅含本次输入 |
| `onTurn.before` | 已加载对话和本次输入。新一轮的 `execution.request` 为空，通过 `turn.addContext`、`turn.bindTool` 等操作组装本轮请求 |
| `onModel.before` | 读取或替换 `call.request`。第一个 Hook 看到已应用模型默认值的请求，后续 Hook 看到上一回调返回时留下的请求。此时 `execution.request` 仍为空 |
| `onModel.after`、`onTool` | 可以查看已发出的请求。模型响应、具体工具参数和执行结果由相应的回调参数提供。本轮尚未提交的内容不会提前进入 `execution.messages` |
| `onTurn.after` | 仍能查看本轮已发出的请求。提交成功后 `messages` 包含本轮结果，失败时保持原样。若本轮未发送请求，`execution.request` 为空 |
| `onExecution.after` | 可以读取本次运行最终的对话、累计用量和完成轮数。`turn` 和 `request` 已清空 |

**读操作通过上下文，写操作通过当前 Hook。** Koaks 信任遵守开发契约的进程内插件。插件作者负责请求改写的合法性、并发安全和副作用。插件应使用 `copy` 替换请求，将传入和交出的列表视为只读。模型返回的工具调用仍须经过框架的调用 ID、工具绑定和参数校验。

### DSL 约定

沿用 Koaks 的作用域和扩展函数风格。构建阶段校验声明，执行阶段才读取用户数据。普通使用者无需导入 `Plugin`、`Hooks` 或调用 `install`。

模型、Agent、工具和 Hook 的 DSL 接收者共用 [`@KoaksDSL`](../common/src/main/kotlin/org/koaks/common/annotation/KoaksDSL.kt)。它由 Kotlin 的 `@DslMarker` 标记，嵌套时只有最内层的 Koaks 接收者可被隐式访问。例如，在 `agent { }` 内配置 `client.responses(modelId) { ... }` 时，模型块中的 `limits` 属于模型，直接给外层 Agent 的 `instructions` 赋值会编译失败。

| 入口 | 约定 |
| --- | --- |
| `model = llm`、`model = client.responses(modelId) { ... }` | 绑定一个已配置的模型。在模型 DSL 内声明容量和默认思考强度。`onModel.before` 可根据当前轮次或业务上下文调整这次请求 |
| `instructions = "..."`、`instructions { ... }` | 简写和分段声明互斥。块内按书写顺序拼接，`dynamic` 每次执行解析一次，跳过空段 |
| `tools { ... }` | 支持无参工具、`tool<Input>`、独立工具对象和工具源。输入以 Kotlin 序列化描述生成 Schema，执行前解码和校验。首版返回文本 |
| `subAgents { ... }` | 注册可委托的 Agent 和职责描述。内置插件将它们绑定为一个 `subagent` 工具，沿用本地工具的校验与执行流程 |
| `skills { ... }` | 用 `source("./skills")` 指定来源，用 `only("review")` 选取 Skill。启用全部时显式写 `all()`。Skill 贡献指令、资源和工具，工具通过同一套绑定和调用流程执行 |
| `limits { ... }` | `maxTurns` 只限制本次执行的轮数，`maxTotalTokens` 覆盖本次执行及其后代的累计用量。单次模型输出上限在模型配置中指定 |
| `hooks { ... }` | 可选的高级入口。按 Agent、Execution、Turn、模型调用和工具调用注册回调，使用与内置插件相同的执行顺序 |

可重复的 `tools` 和 `skills` 块按声明顺序合并。同名工具、重复的单值配置、冲突的选择规则都给出带声明路径的错误。动态发现的冲突在首次发现时报告，并阻止发送有歧义的模型请求。调换 `limits` 和 `tools` 两个块的先后顺序不改变策略顺序。

## 架构

### 编译依赖

箭头从使用方指向依赖项。框架可以用脚本化模型和内存中的提交函数单独测试。

```mermaid
flowchart TD
    App["服务端应用"] --> Agent["agent · DSL 与 Agent"]
    Agent --> Runtime["runtime · 运行与会话"]
    Agent --> Framework["framework · Loop 与插件"]
    Runtime --> Framework
    Framework --> AI["ai-api · 模型契约与 OpenAI / Anthropic 适配器"]
    AI --> Common["common · 共享注解与 ID 生成"]
    Framework --> Common
    Runtime --> Common
    Agent --> Common
    App -->|独立调用模型| AI
    Store["MySQL 适配器"] --> Runtime
    Extension["第三方 DSL 扩展"] --> Agent
```

| 模块 | 拥有的职责 | 约束 |
| --- | --- | --- |
| `agent` | 公开 `agent { }`、`Agent<C>`，将声明编译成不可变配置与 Hook 注册表。通过 `SubAgentPlugin` 实现 `subAgents { }` | 绑定 Runtime，子 Agent 复用同一套 DSL 和 Loop，无需额外公开 `AgentDefinition` |
| `framework` | 定义 `ExecutionRef`、`ExecutionContext`、Hook、事件和结果契约。用一个 Loop 编排模型调用、工具处理和每轮提交 | 依赖 `ai-api` 和 `common`，一次 Loop 只管理自己的 Execution |
| `runtime` | 分配执行身份，管理会话占用、存储版本、父子执行关系、事件交付、取消和资源释放 | 调用 Framework 的 Loop，按根执行隔离临时子会话，复用 `SessionStore` 契约 |
| `ai-api` | 单模型配置、元数据、请求、内容块、事件与用量，以及协议编解码、JDK HTTP 客户端和 SSE 分帧 | 生产代码只依赖 `common` 这一个项目模块。集成测试通过 `agent` 验证跨轮调用 |
| `common` | 提供 `IdGenerator`、DSL 作用域标记 `@KoaksDSL` 和实验性 API 标记 `@ExperimentalKoaksApi` | 不依赖其他项目模块 |

`agent` 模块以 `org.koaks:koaks` 发布，通过 `framework` 传递引入 `ai-api`。应用创建并传入 `Model`，Loop 只使用模型契约。独立调用模型时只需依赖 `org.koaks:ai-api`。三个声明 DSL 接收者的模块都通过 `api` 依赖 `common`，调用方编译时可直接获得同一个作用域标记。`runtime` 只在内部生成执行 ID，通过 `implementation` 依赖 `common`。

内置插件和 DSL 入口先放在 `agent` 模块的不同包内。只实现插件接口的库可以直接依赖 `framework`。需要提供自然 DSL 的扩展依赖 `agent`。上图省略对外 API 的传递依赖。

### 执行 ID

每次收集冷流时，`AgentRuntime` 通过 [`IdGenerator.nextId()`](../common/src/main/kotlin/org/koaks/common/id/IdGenerator.kt) 生成一个随机 UUID v4 字符串作为 `executionId`。同一次执行的 Hook、事件、结果和已提交轮次共用这个 ID。再次收集同一个流会获得新 ID。

应用指定的 `agentId`、根会话 `sessionId` 和模型返回的 `callId` 保留原值。协议适配器按单次响应内的顺序或索引分配内容块 ID，消费方按 `(executionId, turn, blockId)` 关联增量。

### 实验性 API

对尚未稳定的公开声明使用 [`@ExperimentalKoaksApi`](../common/src/main/kotlin/org/koaks/common/annotation/ExperimentalKoaksApi.kt)。Kotlin 调用方可以在使用处添加 `@OptIn(ExperimentalKoaksApi::class)`，也可以用 `@ExperimentalKoaksApi` 将要求传递给自己的调用方。直接使用且未显式接受实验性 API 时，编译器会报错。标记保留在编译产物中，运行时无需检查。

### Framework 与 Runtime 如何协作

**Framework 决定一次执行如何推进，Runtime 负责会话调度、存储和结果交付。** Runtime 按会话归属读取已提交的历史，Loop 将历史与本次输入合并。更换存储实现不影响请求组装流程。

调用方收集 `stream()` 时，`AgentRuntime` 检查会话占用，通过后调用 `AgentLoop.execute()`，同时传入三个回调。

| 回调 | Framework 决定何时调用 | Runtime 提供的行为 |
| --- | --- | --- |
| `history` | `onExecution.before` 放行后读取一次，把历史放在本次输入之前 | 按 `SessionKey` 加载已提交的消息并记住版本。无会话时返回空历史 |
| `commit` | 将轮次编号和 `TurnOutput` 一起提交。成功后更新工作副本和 `completedTurns`，再执行 `onTurn.after` | 组装 `CommittedTurn`，按预期版本原子追加，返回提交状态。无会话时返回 `NotRequired` |
| `emit` | 按执行顺序发送事件载荷和可空的轮次编号。执行级事件的轮次为 `null` | 补上本次执行的 `source` 和递增的 `seq`，按观察范围交付。Runtime 另行发出 `ExecutionStart` 和 `ExecutionEnd` |

单独测试 Framework 时，可以在测试中实现这三个回调，无需创建 `AgentRuntime`。首版保留函数参数。未来若需要将它们合并为 `ExecutionHost`，由 Framework 定义接口、Runtime 提供实现，普通 DSL 调用者无需接触它。

`TurnOutput` 将完整的 `AssistantMessage` 和按调用顺序排列的本地 `ToolResultBlock` 封装为一次提交。Loop 组装下一轮请求、Runtime 恢复会话时都使用 `TurnOutput.messages` 的顺序。服务商执行的工具结果留在原助理消息内。

### JVM 构建与资源管理

五个库模块和[示例应用](../examples/src/main/kotlin/examples)都使用 Gradle 的 `kotlin("jvm")` 插件。`examples` 只直接依赖 `agent`，参与构建和测试，不发布到 Maven Central。源码放在 `src/main/kotlin`，测试放在 `src/test/kotlin`。构建、持续集成和发布只面向 JVM。

框架使用协程、Flow 和 Kotlin 序列化。各模块可按职责直接使用 JVM 生态的库和 JDK API。模型适配器可使用 JVM HTTP 客户端，文件型 Skill 可使用 `java.nio.file`，数据库适配器可使用 JDBC。无需为未来的平台差异预建抽象层。

资源由创建者关闭。应用注入的模型客户端、数据库连接池与 Runtime 可以被多个 Agent 共享，由应用统一关闭。`Agent.close()` 释放 DSL 内部创建且归该 Agent 所有的资源。一次 Execution 只释放自己创建的请求、订阅和临时资源。服务停机时先停止接收新请求，再等待或取消在途 Execution，最后关闭共享资源。

## 状态与隔离

服务端可以把同一会话的下一次请求路由给另一个进程。这样做的代价是每次请求都要明确身份和会话归属，持久化时还要处理并发写入。

**验收条件**　在相同的身份、会话版本和策略下，将 Agent 换成另一个使用相同配置的实例，应该读到相同的历史并按相同的策略组装请求。

| 生命周期 | 数据 | 创建与释放 |
| --- | --- | --- |
| Agent | 只读配置、模型引用、指令模板、工具定义、冻结的 Hook 注册表 | 可在应用启动时创建，供多个协程共享 |
| Execution | `AgentContext<C>`、本次输入、插件临时变量 | 每次执行新建，完成、失败或取消时释放 |
| 模型调用 | `ai-api` 的协议解码状态、内容块顺序和工具参数流边界 | 每次收集模型流时创建，流结束后释放 |
| Turn | 当前请求、冻结的工具绑定、待执行调用和结果 | 一次模型调用及其要求的全部本地工具处理结束后释放 |
| 根会话 | 已提交的轮次、协议续接数据、显式声明的插件持久状态、版本号 | 由应用指定 `sessionId`，可跨请求复用。跨进程恢复需要持久化存储 |
| 临时子会话 | 子 Agent 自己的已提交轮次、协议续接数据、会话级插件状态和版本号 | 首次委托时创建，同一根执行内可连续追问，根执行退出时释放 |

每次调用 `AgentLoop.execute` 都会新建内部的 `ExecutionState`。它持有当前的 `ExecutionContext` 只读快照、当前轮次 `currentTurn` 和执行结果 `result`。Loop 按注册顺序将本次执行的回调放入 `state.hooks`。这个 `ExecutionHooks` 实例只管理 Execution、Turn、Model 和 Tool 四个阶段的回调。

工具定义 `ToolDefinition` 可以跨请求复用。每轮调用 `turn.bindTool(definition)` 时，框架将定义与该 Hook 的 `context.external` 关联，生成仅本轮可用的 `BoundTool`。模型只接收工具的 Schema。

### 会话寻址

```kotlin
data class SessionOwner(val tenantId: String, val userId: String)

data class SessionKey(
    val owner: SessionOwner,
    val agentId: String,
    val sessionId: String
)
```

1. 宿主认证本次请求并构造 `external: C`。根调用指定会话时，Runtime 将它传给 `sessionScope` 解析归属，用稳定的 `id` 区分 Agent。展示用的 `name` 不参与寻址。
2. 根调用不传 `sessionId` 时跳过根会话存储。使用共享存储时要求稳定的 Agent ID 和明确的归属解析规则。缺失时在读取历史之前拒绝请求，禁止退回全局默认租户。
3. 读取、写入、并发控制和缓存都使用完整的 `SessionKey`。同一租户下不同用户默认也互相隔离。共享会话的成员范围由应用定义。
4. `external` 只在调用方明确选取字段加入提示词或工具结果时才影响模型输入。框架不将它写入会话历史或公开事件。恢复会话时由调用者重新提供本次请求的身份和业务上下文。

临时子会话由 Runtime 在根执行内单独寻址，详见[临时子会话与连续追问](#临时子会话与连续追问)。Agent 上的闭包不能捕获本次请求的可变用户对象，插件也不能把最近一次调用的历史或用户信息存入共享字段。

## 执行循环

**Execution 表示一个 Agent 对一次输入的完整执行，Turn 表示 Loop 的一轮迭代。** 一次外部调用启动一个根执行，每次实际启动的委托产生一个独立的子执行。每次执行包含零个或多个 Turn。每个实际开始的 Turn 包含一次逻辑模型调用，以及模型要求的零到多次本地工具调用。

例如模型先请求两个工具，收到结果后再生成回答。这次 Execution 包含两个 Turn。两个工具共享第一轮的上下文和绑定表。第二轮提交后，`completedTurns` 为 2。下次复用该会话时，历史中包含两轮的结果，本次用户输入只出现一次。

Runtime 创建 `ExecutionRef` 并传给 Loop。指定会话时，Runtime 在进入 Loop 前尝试占用会话。Loop 创建本次调用的 `ExecutionContext`，按下列顺序执行 Hook。下面展示成功进入 Loop 的路径。

```text
构建 Agent，校验并冻结配置 → onAgent.created              每个实例一次

每次收集 stream（包括 run 内部的收集）
  Runtime 发出 ExecutionStart → 检查会话占用
  Loop 执行 onExecution.before → 调用 history() → 合并历史和输入
  循环
    进入候选轮次             清空上一轮的请求引用，从当前 messages 重新组装
    onTurn.before           检查轮数上限，组装上下文和工具，首次使用时解析动态指令
    冻结工具绑定，组装请求并通过 Model.prepare 应用默认思考强度与模型输出上限
    onModel.before          按注册顺序传递候选请求，内置预算策略最后估算输入
    通过 ai-api 解析默认值与模型上限，校验模型能力，冻结请求后发出 TurnStart
      ContextInjected / ContextTrimmed → ModelStart
      消费模型流，转发可见内容和本地工具参数分片 ToolInputDelta，验证唯一终态并记录用量
    onModel.after           读取本次模型调用的状态和响应，退出后发送 ModelEnd
    仅对要求本地工具的成功响应，先校验整批调用 ID，再逐个处理
      定位本轮工具，解析并校验完整参数。无效时直接发出 ToolEnd(Skipped)
      onTool.before         查看已校验的调用，按注册顺序运行回调
        ToolStart → 执行本地工具并按需发出 ToolProgress → ToolEnd
      onTool.after          记录本次调用的结果
    调用 commit             提交本轮响应、配对结果与插件状态变更
    onTurn.after → TurnEnd 报告工具结果、用量与提交状态
    没有本地工具请求则返回最终回答，否则带着结果进入下一轮
  onExecution.after → 释放会话占用 → ExecutionEnd(result)

关闭 Agent，释放自有资源 → onAgent.closed                 每个实例一次
```

### Turn 边界

- **模型请求通过检查后才发出 `TurnStart`**。`onTurn.before` 先准备候选轮次，`onModel.before` 再检查组装后的实际请求。任一处决定停止时，没有模型 I/O，也不产生空的 `TurnStart / TurnEnd` 事件。已进入的 Hook 以 `Skipped` 结束。
- **模型完成**只代表一次生成已结束。`onModel.after` 每次逻辑调用执行一次，与流中有多少增量事件无关。将来若引入传输重试，仍属于同一个逻辑调用，不会重新组装请求或多计一轮。
- **工具处理**按模型输出顺序串行执行。先确认整批调用 ID 完整且唯一。未知工具或参数错误生成可配对的错误结果，跳过该次工具 Hook。服务商已经执行的工具不会再由本地派发。
- **本轮完成**要求响应、所有本地工具结果和插件状态一起提交。无会话时只更新本次运行的工作副本。提交成功后递增 `completedTurns`，再执行 `onTurn.after`。工具调用不额外增加轮数。
- **异常退出**时只结束已进入的阶段。模型截断、协议错误、写操作结果未知或提交失败都会结束本轮和 Execution。仍可接收事件时，已开始的 Turn 有且仅有一个 `TurnEnd`。保留先前各轮已提交的消息，当前操作的实际副作用单独报告。`onTurn.after` 的 `commitStatus` 区分无需持久化、未提交、提交成功、版本冲突、提交失败和结果未知。

### 示例时序

下图展示保存草稿的运行过程。Loop 收到完整的模型响应后校验并执行 `save_draft`，将与 `c1` 配对的结果提交到会话，下一轮模型据此回答用户。

```mermaid
sequenceDiagram
    participant App as 应用
    participant RT as Runtime
    participant L as Loop
    participant M as Model
    participant T as 草稿工具
    App->>RT: 收集 editor.stream(input, user, chatId)
    RT-->>App: ExecutionStart
    RT->>RT: 占用会话
    RT->>L: execute，传入 history、commit、emit
    L->>L: onExecution.before
    L->>RT: history()
    RT-->>L: 返回历史，Runtime 记住版本 v7
    L-->>RT: TurnStart → 上下文事件 → ModelStart
    L->>M: 第 1 轮，发送模型请求
    M-->>L: ModelEvent.ToolCallStart / ToolCallDelta / ToolCallEnd(call)
    L-->>RT: ToolInputStart / ToolInputDelta / ToolInputEnd (c1)
    M-->>L: ModelEvent.End · ToolCalls
    Note over L,M: onModel.after
    L-->>RT: ModelEnd(Completed, ToolCalls)
    RT-->>App: 转发事件
    L->>L: 校验整批调用 ID，查找工具并解码 c1 的参数
    L->>L: onTool.before
    L-->>RT: ToolStart(c1, save_draft)
    L->>T: save_draft(c1)
    T-->>L: 已保存
    L-->>RT: ToolEnd(Success, c1, save_draft)
    Note over L,T: onTool.after
    L->>RT: 提交第 1 轮，含 c1 和结果
    RT-->>L: v8
    L->>L: onTurn.after
    L-->>RT: TurnEnd → TurnStart → 上下文事件 → ModelStart
    L->>M: 第 2 轮，附带 c1 的结果
    M-->>L: ModelEvent.TextDelta
    L-->>RT: 转发文本增量
    RT-->>App: TextDelta
    M-->>L: ModelEvent.End · Stop
    L-->>RT: ModelEnd(Completed, Stop)
    RT-->>App: 转发事件
    L->>RT: 提交第 2 轮，含最终回答
    RT-->>L: v9
    L->>L: onTurn.after
    L-->>RT: TurnEnd
    L->>L: onExecution.after
    L-->>RT: ExecutionResult
    RT->>RT: 释放会话占用
    RT-->>App: ExecutionEnd(result)
```

第一轮参数收齐后，模型仍可能报告输出达到上限。此时接收者已经看到 `ToolInputEnd`，随后收到 `ModelEnd(Incomplete, Length)`。工具 Hook 和草稿工具都不会被调用。本轮未提交，Execution 以 `Incomplete` 结束。

## 模型协议

### 模型配置的边界

宿主应用管理服务商、凭证、模型列表、存储、用户选择和切换。应用可以从数据库读取配置，也可以在 Kotlin 代码中直接创建模型。Koaks 接收已选定的 `Model`，无需全局注册表或模型目录。`Agent.run` 和 `Agent.stream` 保持原有签名。

[`ModelInfo`](../ai-api/src/main/kotlin/org/koaks/ai/ModelInfo.kt) 是模型对外提供的只读快照。运行前读取 `llm.info`，从 `onExecution.before` 开始，回调可以通过 `context.execution.model` 读取同一份信息。模型实例私有保存默认思考强度。连接地址、认证信息、HTTP 客户端和默认参数对象都不进入元数据。

| 类型 | 字段 | 用途 |
| --- | --- | --- |
| `ModelRef` | `provider`、`id`、`protocol` | 宿主指定的公开服务商标识、模型 ID、所选协议。相同协议可用于不同服务商 |
| `ModelLimits` | `contextWindow`、`maxInputTokens`、`maxOutputTokens` | 单次请求的共享窗口、独立输入上限、硬输出上限。已知数值必须为正，未知值为 `null` |
| `ModelCapabilities` | `input`、`output`、`reasoningEfforts` | 输入和输出分别声明 `Text`、`Image`、`Audio`、`Video`、`File`，思考档位使用 `ReasoningEffort`。空集合表示该项未声明 |

每次调用模型工厂都会创建独立的 [`ModelConfig`](../ai-api/src/main/kotlin/org/koaks/ai/ModelConfig.kt)。构建完成时复制能力集合，后续修改原集合或构建器不会改变已创建的模型。下面是一个示意配置。

```kotlin
val assistant = agent {
    model = client.responses(modelId) {
        limits = ModelLimits(contextWindow = 128_000, maxInputTokens = 120_000, maxOutputTokens = 16_384)
        capabilities = ModelCapabilities(
            input = setOf(Modality.Text, Modality.Image),
            output = setOf(Modality.Text),
            reasoningEfforts = setOf(ReasoningEffort.Medium, ReasoningEffort.High),
        )
        reasoningEffort = ReasoningEffort.Medium
    }
}
```

宿主声明的非空 `input` 和 `reasoningEfforts` 限制允许发送的用户输入类型和思考档位。超出声明范围时，在启动生成前抛出 `UnsupportedModelInputException`。协议仍负责具体格式、来源和参数校验。`output` 用于选型和策略判断，声明支持图片输出不会自动启用图片生成工具。

### 一个模型，一条生成路径

`ai-api` 处理单次模型调用。上层只需要一个已绑定的 `Model`。模型可以单独使用，也可以传给 `agent { model = llm }`。Framework 调度工具执行，Agent 插件限制轮数，Runtime 提交会话。

[OpenCode v2.6.4](https://github.com/anomalyco/opencode/releases/tag/v2.6.4) 的 `@opencode/ai` 同时提供 [单次生成与工具循环](https://github.com/anomalyco/opencode/blob/v2.6.4/packages/ai/src/text.ts#L183-L239)。Koaks 借用单次生成的设计，工具循环只在 `framework` 实现一次，确保每次本地调用都经过同一套 Hook。

```kotlin
data class ModelRef(val provider: String, val id: String, val protocol: String)

data class ModelInfo(
    val ref: ModelRef,
    val limits: ModelLimits = ModelLimits(),
    val capabilities: ModelCapabilities = ModelCapabilities(emptySet(), emptySet()),
)

interface Model {
    val info: ModelInfo
    val ref: ModelRef get() = info.ref

    // prepare 和 generate 都提供默认实现，此处只列签名。
    fun prepare(request: ModelRequest): ModelRequest
    fun stream(request: ModelRequest): Flow<ModelEvent>

    suspend fun generate(
        request: ModelRequest,
        onContent: suspend (ModelEvent.Content) -> Unit = {},
    ): ModelResponse
}

data class ModelRequest(
    val messages: List<Message>,
    val instructions: String? = null,
    val tools: List<ToolSchema> = emptyList(),
    val maxOutputTokens: Int? = null,
    val reasoningEffort: ReasoningEffort? = null
)

enum class ReasoningEffort { None, Minimal, Low, Medium, High, XHigh, Max }

enum class FinishReason { Stop, ToolCalls, Length, Filtered, Error, Unknown }

data class ModelResponse(
    val message: AssistantMessage,
    val finish: FinishReason,
    val usage: Usage? = null,
    val rawFinish: String? = null
)
```

[ModelEvent.kt](../ai-api/src/main/kotlin/org/koaks/ai/ModelEvent.kt) 只定义模型事件。所有具体类型直接声明在 `ModelEvent` 下，采用 `ModelEvent.TextStart`、`ModelEvent.ToolCallDelta` 这样的扁平名称。`ModelEvent.Content` 是内容事件的公共接口，供适配器发送内容和 `generate` 回调使用。`ModelEvent.TextEnd` 只结束一个文本块，整次生成以唯一的 `ModelEvent.End(response)` 结束。

```text
ModelEvent.Content
    TextStart       TextDelta       TextEnd
    ReasoningStart  ReasoningDelta  ReasoningEnd
    ImageStart      ImagePreview    ImageEnd
    ToolCallStart   ToolCallDelta   ToolCallEnd
    ToolResult      服务商已执行的工具结果

ModelEvent.End      完整响应和用量
```

[`generate`](../ai-api/src/main/kotlin/org/koaks/ai/Model.kt) 是 `Model` 接口的默认方法，最小实现只需提供 `info` 和 `stream`。它收集一次 `stream(request)`，把内容交给 `onContent`，读完整条流后原样返回 `ModelEvent.End.response`。消息只在流中组装一次。终态缺失、重复或后面仍有事件时抛出 `ModelProtocolException`。传输异常、收集器异常和取消原样传播。先收集 `stream` 再调用 `generate` 会产生两次请求。

```kotlin
val response = llm.generate(request) { event ->
    when (event) {
        is ModelEvent.TextDelta -> appendText(event.blockId, event.text)
        is ModelEvent.TextEnd -> replaceText(event.blockId, event.text)
        is ModelEvent.ToolCallEnd -> showCall(event.call.callId, event.call.name)
        else -> Unit
    }
}
```

### 替换本次模型请求

[`ModelBefore`](../framework/src/main/kotlin/org/koaks/framework/Hooks.kt) 继承 `context`、`events` 和 `stop()`，只增加一个可赋值的 `var request: ModelRequest`。`ModelRequest` 仍是不可变值。插件通过 `copy` 替换消息、指令或生成参数，赋值时不触发模型调用、参数解析或预算计算。

```kotlin
onModel {
    before { call ->
        call.request = call.request.copy(
            messages = call.request.messages + UserMessage("这次只列出缺货商品。"),
            maxOutputTokens = 512,
        )
    }
}
```

1. 每轮从 `execution.messages` 和本轮工具绑定组装请求。Loop 应用模型默认值后，把候选请求保存在 [`TurnState.candidate`](../framework/src/main/kotlin/org/koaks/framework/TurnState.kt)。
2. 每个 `before` 正常返回后，框架将 `call.request` 直接交给下一个回调。后一次赋值覆盖前一次，拆分或合并 Hook 不改变赋值语义。回调之间不复制列表，也不合并各次写入的参数。
3. 内置 Token 预算策略最后运行，按改写后的输入和累计用量计算剩余额度。随后 ai-api 解析模型默认值与上限，检查已声明的输入类型和思考强度，超出能力时以 `unsupported_input` 失败。
4. 检查通过后，Loop 为消息和工具列表生成一次只读快照，将同一份请求写入 `execution.request` 并传给模型。前置回调停止或检查失败时，该字段保持为空，不启动模型或发出轮次与模型的起止事件。临时改写不进入会话历史，也不影响下一轮或并发执行。

框架从 `onTurn.before` 建立的绑定表查找本地工具执行器。插件作者负责让请求中的声明与实际绑定相符，框架不在发送前逐项比对 Schema。向 `request.tools` 添加声明不会注册执行器。模型请求调用未绑定工具时，框架按 `unknown_tool` 跳过该调用。

### 生效参数与上下文窗口

`Model.prepare(request)` 是无 I/O 的幂等操作。独立调用时，`eventModel` 在收集流时解析参数。Loop 在进入 `onModel.before` 前和冻结最终请求时调用同一方法。协议编码器直接读取 `request.maxOutputTokens` 和 `request.reasoningEffort`。

1. 模型的输出上限只在 `ModelLimits.maxOutputTokens` 中声明。每次请求沿用该上限。`ModelRequest.maxOutputTokens` 可为本次请求设置更低的上限。上例未指定时使用 16384，指定 8192 时使用 8192，指定 20000 时仍使用 16384。
2. 普通 Hook 可以提高、降低或清空 `maxOutputTokens`。最终额度取最后一次请求值、剩余执行预算、模型上限中已知值的最小值。设为 `null` 会清除本次请求的指定值，预算与模型上限仍然生效。三者都未指定时保留 `null`。
3. 冻结后，`execution.request` 和协议编码使用相同的参数。如果到编码时上限仍未知，Chat Completions 和 Responses 省略对应字段。Messages 必须发送 `max_tokens`，因此在发起 HTTP 请求前抛出 `UnsupportedModelInputException`，Agent 报告 `unsupported_input`。

[请求 Hook 示例](../examples/src/main/kotlin/examples/RequestHooks.kt) 中，两个 Hook 依次设置 512 和 2048。总预算 1100 扣除输入估算 76 后剩余 1024，模型上限为 16384，最终发送 `min(2048, 1024, 16384) = 1024`。运行 `./gradlew -q :examples:runRequestHooks` 可离线查看三步结果。

上下文策略可按当前候选请求预留输出空间。已知共享窗口和输出额度时，先从 `contextWindow` 扣除预留输出，再与已知的 `maxInputTokens` 取较小值，最低为零。例如预留模型的全部输出额度时，输入上限为 `min(128000 - 16384, 120000) = 111616`。计算时还要考虑指令、工具定义、附件及历史。缺少窗口或预留输出数据时，无法准确计算共享窗口余额。最终值可在 `onModel.after` 通过 `call.context.execution.request?.maxOutputTokens` 读取。元数据本身不会改写历史或触发摘要生成。

### 思考强度

每轮从模型实例绑定的默认强度开始。在 `onModel.before` 中可以读取 `call.context.external` 的用户偏好，通过 `call.request = call.request.copy(reasoningEffort = effort)` 覆盖本轮强度。设为 `null` 时，后续 Hook 读到 `null`，最终解析时恢复模型默认值。模型也未设置时省略字段。`ReasoningEffort.None` 是显式档位。

Chat Completions 编码为 `reasoning_effort`，Responses 编码为 `reasoning.effort`，Messages 编码为 `output_config.effort`。单独设置强度不改变输出上限、推理可见性或思考模式。Messages 在发送前拒绝 `None`、`Minimal`，其他档位由所选模型校验。具体取值见[思考强度](../README-zh.md#思考强度)。

### 多模态输入和输出

[`UserMessage`](../ai-api/src/main/kotlin/org/koaks/ai/Message.kt) 持有不可变的 `List<InputBlock>`。文本、图片、文件、音频和视频按出现顺序编码，单个文本块保留原有的字符串请求格式。私有推理和工具调用不能充当用户输入。会话只在第一轮提交时保存这条原始消息，后续工具轮次和重载会话均复用附件。

[`MediaSource`](../ai-api/src/main/kotlin/org/koaks/ai/Media.kt) 支持 URL、内联字节或 Base64、已有文件 ID。SDK 不自行获取远程文件。服务商负责解析地址或文件 ID。调用方管理文件访问范围、有效期和会话中的数据保留。内联数据会随历史重复发送，估算预算时应考虑附件。

各协议支持的组合见[多模态输入与图片生成](../README-zh.md#多模态输入与图片生成)。不支持的组合在编码阶段抛出 `UnsupportedModelInputException`，Agent 返回 `unsupported_input`。模型能力或账户限制导致的服务端拒绝沿用模型失败路径。

Responses 使用服务端 `video_read` 处理已上传的视频，按 `call_id` 关联读取请求和结果。只有显式设置 `ImageGeneration` 才向模型提供图片生成工具。两个工具均由服务商执行，不进入本地工具派发。图片按首次出现的位置与文本交错，只有最终图片写入助理消息。续接所需的原生输出项随原消息私有保存。

### 适配第三方 SDK

[事件工厂](../ai-api/src/main/kotlin/org/koaks/ai/EventModel.kt) 允许适配器只发出 `ModelEvent.Content`。每次收集启动独立的协程调用路径。适配器在收集协程中顺序发送内容，确认整次响应结束后返回 `ModelFinish`。传输中断时抛出异常。工厂负责组装并发出唯一的 `ModelEvent.End`。

```kotlin
val echo = eventModel(ModelRef("local", "echo", "test")) { request ->
    val text = (request.messages.last() as UserMessage).text
    emit(ModelEvent.TextStart("t"))
    emit(ModelEvent.TextDelta("t", text))
    endText("t")
    ModelFinish(FinishReason.Stop)
}
```

**新增模型统一走 `eventModel`。** 内置适配器通过 [ProviderClient](../ai-api/src/main/kotlin/org/koaks/ai/providers/ProviderClient.kt) 接入。文本或公开推理摘要只有分片时，调用 `endText(id)` 或 `endReasoning(id)`。服务商提供最终全文时，将它作为第二个参数传入，空字符串也会覆盖先前的增量。这两个方法发出带全文的块结束事件，并返回同一份文本，便于 Messages 协议保存回放数据。

[ToolStream](../ai-api/src/main/kotlin/org/koaks/ai/providers/protocol/Protocol.kt) 处理工具参数的协议差异，确认调用时解析一次完整 JSON 对象。适配器按服务商返回的内容选择发送方式。

- 服务商逐段返回参数时，先发送 `ModelEvent.ToolCallStart`，每个 `ModelEvent.ToolCallDelta(callId, fragment, executor)` 沿用同一执行方，最后发送 `ModelEvent.ToolCallEnd(call)`。
- 服务商仅提供完整调用时，直接发送 `ModelEvent.ToolCallEnd(call)`。`eventModel` 在它之前补一条 `ModelEvent.ToolCallStart`，不合成参数分片。

给模型包装日志或追踪时，实现 `Model` 并转发 `info`、`prepare`，包装 `stream`。Kotlin 的 `Model by delegate` 也会转发 `generate`，从而绕过包装后的 `stream`。参见[示例中的 trace](../examples/src/main/kotlin/examples/AgentEvents.kt)。

### 服务商和协议分开

OpenCode 用 [Model](https://github.com/anomalyco/opencode/blob/v2.6.4/packages/ai/src/model.ts#L18-L49) 描述模型与接入方式，用 [LLMRequest](https://github.com/anomalyco/opencode/blob/v2.6.4/packages/ai/src/schema/messages.ts#L484-L500) 表达一次请求。[OpenAI Provider](https://github.com/anomalyco/opencode/blob/v2.6.4/packages/ai/src/providers/openai.ts#L93-L109) 可以选择 Responses 或 Chat Completions。[Protocol](https://github.com/anomalyco/opencode/blob/v2.6.4/packages/ai/src/route/protocol.ts#L14-L83) 负责请求体和响应分片的转换。Koaks 保留这个分工，对外继续提供一个 Kotlin 模型接口。

| 职责 | 持有的内容 | 变化示例 |
| --- | --- | --- |
| Provider 客户端 | 绑定宿主提供的端点、凭证和公开服务商 ID，按协议创建模型 | 接入另一个兼容 Chat Completions 的服务时复用已有协议 |
| Protocol | 从统一请求编码原生请求体，为每次响应新建解码状态，将一帧转为零到多个模型事件 | 同一个服务可同时绑定 Chat Completions 与 Responses |
| Transport | 连接、鉴权发送、超时、取消和 SSE 等分帧方式 | 多个服务商可复用同一个 HTTP 客户端和连接池 |
| Model | 绑定协议、传输与默认思考强度，公开 `ModelInfo`、参数解析和单次调用接口 | Agent 与测试模型均只依赖 `Model` |

例如应用可在同一个 Provider 上分别创建 `openai.responses(modelId)` 和 `openai.chatCompletions(modelId)`，另一家使用 `anthropic.messages(modelId)`。这些工厂返回相同类型的 `Model`。请求无须再次指定端点、密钥或模型 ID。只有实现提供方适配器时才需要处理协议和传输细节。

[官方适配器](../ai-api/src/main/kotlin/org/koaks/ai/providers) 随 `ai-api` 发布。应用从 `org.koaks.ai.providers` 导入 `OpenAI` 和 `Anthropic`，可指定带版本路径的 `baseUrl`、共享的 `HttpClient`、超时和公开的 `providerId`。不同模型通过各自的配置块设置容量、能力和默认思考强度。`chatCompletions` 额外支持 `videoUrl`，`responses` 额外支持 `imageGeneration`。

[ProviderClient](../ai-api/src/main/kotlin/org/koaks/ai/providers/ProviderClient.kt) 负责绑定模型、协议和传输，并为每次调用创建解码器。`HttpTransport` 只发送请求和交付 SSE 帧。[协议目录](../ai-api/src/main/kotlin/org/koaks/ai/providers/protocol) 中的 `chat`、`responses` 和 `messages` 各自管理协议实现与序列化类型。共享层保留协议契约、通用编解码逻辑和多种协议共用的类型。

协议内部用 Kotlin 序列化类定义请求体、流式分片和用量。Responses 和 Messages 通过密封接口区分事件与内容块。每种协议分别处理服务商特有的事件和停止原因，未知的停止原因映射为 `Unknown` 并保留原值。动态工具参数、JSON Schema 以及必须原样回传的服务商字段保留原生结构。协议类型在 `ai-api` 内部使用，应用通过 `org.koaks.ai` 的统一模型契约收发消息。

服务商实例可以共享。请求的解码器、内容和用量都在每次收集时新建。默认超时为 120 秒，用于等待响应头和后续读取。取消时中止在途请求或释放响应体。服务商只关闭自己创建的客户端。传输层不自动重放失败的请求。

### 模型事件与完整消息

OpenCode 在 [StreamEvent](https://github.com/anomalyco/opencode/blob/v2.6.4/packages/ai/src/schema/events.ts#L161-L324) 中把文本、推理、参数分片、完整工具调用和结束信号分开。[ResponseFold](https://github.com/anomalyco/opencode/blob/v2.6.4/packages/ai/src/schema/events.ts#L400-L574) 负责把这些事件组装为有序的助理消息。[stream](https://github.com/anomalyco/opencode/blob/v2.6.4/packages/ai/src/text.ts#L183-L199) 在结束时给出最终消息，[generate](https://github.com/anomalyco/opencode/blob/v2.6.4/packages/ai/src/route/client.ts#L449-L462) 也使用同一套组装规则。

Pi 的 [AssistantMessageEvent](https://github.com/earendil-works/pi/blob/v1.12.0/packages/ai/src/types.ts#L844-L876) 同样区分块增量和整次响应，`toolcall_end` 带回完整调用。

Koaks 使用 `ModelEvent.Content` 表达标准化的流式内容事件，对应 OpenCode 的 `StreamEvent` 中的内容部分。协议解码器把服务商的帧转为这些事件，最后返回 `ModelFinish`，其中包含停止原因、用量与私有续接数据。

```text
Provider Stream
    ↓ 协议解码器
ModelEvent.Content
    ↓ 每次收集独立处理
ResponseFold
    ├── 按 blockId 累积文本和公开推理摘要
    ├── 按 callId 收集工具调用和服务商工具结果
    ├── 保留已确认的图片
    └── 按首次出现的顺序组装 AssistantMessage
            ↓ 结合 ModelFinish
        ModelEvent.End(response)
```

| `ModelEvent` 类型 | 语义 |
| --- | --- |
| `TextStart / TextDelta / TextEnd` | 按 `blockId` 追加增量。`TextEnd.text` 是校正后的全文，不能重复追加 |
| `ReasoningStart / ReasoningDelta / ReasoningEnd` | 仅携带可展示的推理摘要，可以完全省略这一组 |
| `ImageStart / ImagePreview / ImageEnd` | 开始时预留位置，按预览序号更新，只有成图进入最终消息 |
| `ToolCallStart / ToolCallDelta` | `ToolCallStart` 标记 `callId`、`name` 和 `executor`。每个 `ToolCallDelta` 都携带 `callId`、`fragment` 和 `executor`，其中分片可以是尚未闭合的 JSON |
| `ToolCallEnd(call)` | 携带完整 `ToolCallBlock`。`ResponseFold` 根据同一调用是否已有开始事件，决定是否补齐 `ToolCallStart`。无法解析的本地调用保留 ID，并令 `call.input = null` |
| `ToolResult(result)` | 服务商已执行的工具结果，必须与已完成的服务商调用配对 |
| `End(response)` | 单次生成的唯一终态，包含完整助理消息、停止原因和用量 |

[ResponseFold](../ai-api/src/main/kotlin/org/koaks/ai/ResponseFold.kt) 在块首次出现时固定位置。即使两个工具的参数交错且逆序结束，最终消息仍保留首次出现的调用顺序。可展示的文本和推理摘要只在这里累积。协议层保留原生帧索引、工具参数解析和签名等协议专有状态。模型因长度限制结束时，尚未关闭的文本块保留已收到的内容。

每个内容事件经过校验和边界补全后立即交给 `stream` 的收集器。Agent 通过 `generate` 的 `onContent` 回调把这些事件逐条映射为公开载荷，运行时分配序号并交付。最终响应由同一次收集返回给 `AgentLoop`。

**工具参数与执行决策分开。** `ResponseFold` 在交付分片前检查调用是否仍然开放、执行方是否一致，结束时再核对名称与执行方。`ToolCallEnd.call` 直接进入最终助理消息。模型流正常结束并校验整批调用 ID 后，`ToolDispatcher` 根据这条消息校验本轮绑定和参数。`input = null` 产生 `invalid_input`，跳过工具 Hook 和执行。截断、断流和重复终态都不会触发工具执行。

`AssistantMessage` 连同必要的协议续接数据一起保留，下一轮可直接作为历史消息。签名、加密内容和原生引用归属于对应的协议和消息，不能进入公开事件或普通日志。改写历史或切换协议后，丢弃已失效的可选引用。若缺失协议要求的必要数据，明确报告不支持。

适配器私有的 [ContinuationKey](../ai-api/src/main/kotlin/org/koaks/ai/Continuation.kt) 通过 `bind` 包装不可变续接数据，随 `ModelFinish` 进入原助理消息。只有同一个键能通过 `read(message)` 取得数据。其他键读取可选数据得到空值，读取必需数据会抛出协议错误。重新从公开内容块构造消息会丢失续接数据。内存会话直接保留原消息。

### 终态如何驱动 Loop

先读完整条模型流再做决定。末尾可能还有用量帧。适配器须在确认流正常结束后发出唯一的 `ModelEvent.End`。缺失、重复终态或终态之后出现内容事件均算协议错误。传输异常由 Loop 转为运行失败，外部取消原样传播。

| `response.finish` | Loop 行为 |
| --- | --- |
| `Stop` | 没有待执行的本地调用。提交最终回答，结束 Execution |
| `ToolCalls` | 有待处理的本地调用。先验证整批 ID，再校验工具绑定与输入，执行并回填结果 |
| `Length`、`Filtered`、`Unknown` | 返回 `ExecutionResult.Incomplete`，保留可见的部分输出供展示，本轮不提交，不执行本地工具 |
| `Error` | 返回 `ExecutionResult.Failed`，本轮不提交，不执行本地工具 |

由适配器结合原生原因和待处理调用归一化 `finish`。仅在正常成功结束时，才能依据是否有本地调用区分 `Stop` 和 `ToolCalls`。服务商已经执行的调用不计入待执行列表。截断或失败优先于已出现的工具意图。无法解析但可配对的本地输入作为错误结果回填。缺少可靠的调用 ID 或归一化结果自相矛盾时，拒绝提交本轮响应。`rawFinish` 仅供协议诊断。

`Usage` 按单次模型调用结算，采用 [OpenCode 的总量与明细口径](https://github.com/anomalyco/opencode/blob/v2.6.4/packages/ai/src/schema/events.ts#L40-L78)。输入总量包含缓存命中部分，输出总量包含推理部分。明细用于解释构成，不再次累加。未知用量保留为空，Execution 另行标明统计是否完整。

`cacheReadInputTokens` 和 `cacheWriteInputTokens` 都计入输入总量，`reasoningTokens` 计入输出总量。两次合并的用量中只要一方缺少某项明细，该项合计就保持未知。缺少明细不影响已知总量的完整性。Messages 的累计用量取最后报告的值。

### 协议适配约束

| 协议 | 分片如何定位 | 必测边界 |
| --- | --- | --- |
| [OpenAI Chat Completions](https://developers.openai.com/api/reference/resources/chat/subresources/completions/streaming-events/) | 首版只处理一个候选，按工具下标合并分片并保留调用 ID | `finish_reason` 之后可能仍有 `choices=[]` 的用量帧 |
| [OpenAI Responses](https://developers.openai.com/api/docs/guides/function-calling) | 按输出项与内容位置定位，区分 `item_id` 和回填结果的 `call_id` | [内容项结束](https://developers.openai.com/api/docs/guides/streaming-responses)后仍要检查整次响应是否完成、截断或失败 |
| [Anthropic Messages](https://platform.claude.com/docs/en/build-with-claude/streaming) | 按块下标合并 `input_json_delta`，允许没有增量的完整块 | [工具回合](https://platform.claude.com/docs/en/build-with-claude/thinking-tool-workflows)可能需要原样回传包含签名的思考块 |

`Reasoning` 只表示提供方实际公开、允许展示的内容，标明摘要等类型。没有可见内容时可以完全没有这组事件。[OpenAI 的推理续接数据](https://developers.openai.com/api/docs/guides/reasoning)与可展示内容分开保存。

## 事件与结果

### 两层事件，每轮一次提交

OpenCode 的 [会话执行器](https://github.com/anomalyco/opencode/blob/v2.6.4/packages/core/src/session/runner/publish-stream-event.ts#L456-L533) 将模型流转换为带会话和消息标识的 [SessionEvent](https://github.com/anomalyco/opencode/blob/v2.6.4/packages/schema/src/session-event.ts#L333-L534)。例如模型层的 `text-delta` 在会话层成为 `session.text.delta`，通过 `assistantMessageID` 和 `ordinal` 定位文本块。增量只供实时消费，`session.text.ended` 携带可恢复的完整文本。`session.step.streamed` 标记模型流结束，`session.step.ended` 标记步骤成功结束。

Koaks 保留这个分层，按服务端请求交付事件。一次 Execution 可以没有 Session，因此对外的关联键是 `executionId`。跨请求恢复使用已有的 `CommittedTurn`，无需把每条增量写入数据库。

| 层次 | 谁产生、谁使用 | 传递的内容 |
| --- | --- | --- |
| `ModelEvent` | `ai-api` → Loop 或直接调用模型的程序 | 一次生成的原始参数片段、内容块、完整调用和最终响应 |
| `AgentEvent` | Framework 与 Runtime → 本次执行的事件接收者 | 模型与上下文、可见内容、本地工具参数增量与执行结果、进度和自定义事件 |
| `CommittedTurn` | Runtime → SessionStore | 可供下次请求恢复的完整消息、配对结果和必要的私有续接数据 |

Loop 收到 `ModelEvent.End` 后决定是否执行工具或结束运行。只有本轮工具处理和提交都有结论后，消费者才收到 `TurnEnd`。公开的 `TextEnd` 可以修正一段文字，不能据此判定保存成功。

### 事件定义、转换和交付

| 位置 | 负责的行为 |
| --- | --- |
| [ModelEvent.kt](../ai-api/src/main/kotlin/org/koaks/ai/ModelEvent.kt) 与 [AgentEvent.kt](../framework/src/main/kotlin/org/koaks/framework/AgentEvent.kt) | 只声明事件类型和载荷字段 |
| [eventModel](../ai-api/src/main/kotlin/org/koaks/ai/EventModel.kt) 与 [ResponseFold](../ai-api/src/main/kotlin/org/koaks/ai/ResponseFold.kt) | 每次收集独立管理模型流状态，校验调用身份，补齐缺失的起始事件，组装最终消息 |
| [ModelEventMapper.kt](../framework/src/main/kotlin/org/koaks/framework/ModelEventMapper.kt) | `toAgentPayload()` 只读取当前事件，返回一个公开载荷或 `null`。`endEvent()` 只映射模型响应的状态、原因和用量。两个函数均无状态 |
| [AgentEventEmitter](../framework/src/main/kotlin/org/koaks/framework/AgentEventEmitter.kt) | 校验应用上报的进度和事件名，按序向 Runtime 发送载荷，保留收集器异常。Hook 和工具只拿到受限的 `ExecutionEvents` |
| [AgentLoop](../framework/src/main/kotlin/org/koaks/framework/AgentLoop.kt) 与 [ToolDispatcher](../framework/src/main/kotlin/org/koaks/framework/ToolDispatcher.kt) | 根据完整响应、轮次状态和工具绑定决定是否执行工具、提交本轮或结束执行 |
| [AgentRuntime](../runtime/src/main/kotlin/org/koaks/runtime/AgentRuntime.kt) | 提供执行身份和递增序号，管理会话占用，发送执行的开始与结束 |

[天气示例](../examples/src/main/kotlin/examples/QuickStart.kt) 通过一次 `stream` 收集打印本次执行的全部 Agent 事件。[打印器](../examples/src/main/kotlin/examples/AgentEventPrinter.kt) 按序号实时输出，保留每条增量，并在轮次边界分隔。

[库存示例](../examples/src/main/kotlin/examples/AgentEvents.kt) 的离线模式用两轮执行展示全部 25 类 Agent 事件，共 36 条。加上 `--show-model` 后，带 `↳` 的行来自模型，带序号的行来自 Agent。`ToolCallEnd` 对应 `ToolInputEnd`，随后 `ModelEvent.End` 对应 `ModelEnd`。本地调用通过校验并完成 `onTool.before` 后发出 `ToolStart`。

```sh
./gradlew -q :examples:runAgentEvents --args="--scripted --show-model --show-hooks"
```

加上 `--show-hooks` 后，带 `•` 的行显示模型和工具 Hook 的回调。它们与事件来自同一次执行，不占用事件序号。

### 调用者只匹配一个载荷

`AgentEvent.source` 与产生事件的 `ExecutionContext.ref` 共享同一份执行身份。`source.agentId` 对应 `execution.agent.id`，`source.executionId` 对应本次执行的 `ExecutionResult.executionId`，`source.sessionId` 可将同一子会话的多次执行关联起来。Framework 只映射允许公开的字段，客户端通过一个 `when` 同时处理内容和生命周期。原始 `ModelEvent` 不进入公开载荷。

```kotlin
data class AgentEvent(
    val source: ExecutionRef,
    val seq: Long,
    val turn: Int?,
    val payload: EventPayload
)

sealed interface EventPayload
```

[AgentEvent.kt](../framework/src/main/kotlin/org/koaks/framework/AgentEvent.kt) 将具体载荷定义为 `org.koaks.framework` 包下的顶层类型，都直接实现 `EventPayload`。例如，模型流中的 `ModelEvent.TextDelta` 映射为 `TextDelta`，本地工具的 `ModelEvent.ToolCallDelta` 映射为 `ToolInputDelta`。应用通过 `event.payload` 匹配这些类型。

```kotlin
import org.koaks.core.stream
import org.koaks.framework.*

editor.stream("保存周报", external = user, sessionId = "weekly").collect { event ->
    when (val part = event.payload) {
        is ContextInjected -> showSource(part.source, part.count)
        is ModelStart -> showModel(part.provider, part.modelId)
        is TextStart -> beginBlock(part.blockId)
        is TextDelta -> appendText(part.blockId, part.text)
        is TextEnd -> replaceText(part.blockId, part.text)
        is ToolInputStart -> showTool(part.callId, part.name)
        is ToolStart -> showRunning(part.callId, part.name)
        is ToolEnd -> showOutcome(part.callId, part.status, part.reason)
        is ExecutionEnd -> showResult(part.result)
        else -> Unit
    }
}
```

每次执行从 `seq = 1` 开始递增。`(source.executionId, seq)` 唯一标识一条事件。`turn` 从 1 开始，执行级事件的 `turn` 为空。按 `(executionId, turn, blockId)` 定位内容块，按 `(executionId, turn, callId)` 定位工具调用。不同块和不同调用可以交错。规划中的 `TREE` 保留各执行自己的序号，跨执行展示按 Flow 接收顺序排列。

### 公开事件契约

| 事件 | 触发条件和字段 |
| --- | --- |
| `ExecutionStart / ExecutionProgress / ExecutionEnd` | Runtime 在尝试占用会话前发出开始事件。应用可以报告 `summary`、`completed` 和 `total`，结束时从 `result` 读取最终结果。 |
| `TurnStart / TurnEnd` | 前置检查全部通过后开始。工具与提交处理完毕，轮次 Hook 退出后报告 `status`、`commitStatus` 和本轮 `usage`。 |
| `ContextInjected` | 每次非空注入报告 `source`、非空片段数 `count` 和可选的批次估算 `estimatedTokens`。内置指令来源为 `instructions`，自定义注入默认来源为 `hook`。若模型 Hook 改写了组装后的指令文本，框架无法确认原片段的归属，本轮省略原有的注入事件。 |
| `ContextTrimmed` | 每轮至多报告一次，使用最后一次裁剪的 `removedMessages` 和 `reason`，`remainingMessages` 包括当前输入。最后一次设为 0，或模型 Hook 改写了裁剪后的消息列表时，省略该事件。 |
| `ModelStart / ModelEnd` | 开始时携带 `provider` 和 `modelId`。结束时携带 `status`、可空的 `reason` 和 `usage`。模型、轮次和执行结果中的用量存在包含关系，不能重复累加。 |
| `TextStart / TextDelta / TextEnd` | 按块追加增量，收到 `TextEnd` 时用完整文本覆盖已有内容。 |
| `ReasoningStart / ReasoningDelta / ReasoningEnd` | 按块显示公开推理摘要，收到 `ReasoningEnd` 时用完整摘要覆盖已有内容。无公开摘要时省略这些事件。 |
| `ImageStart / ImagePreview / ImageEnd` | 预览图按块更新，最终成图替换预览。输入附件和服务商原生引用不进入事件。 |
| `ToolInputStart / ToolInputDelta / ToolInputEnd` | 开始时报告 `callId` 和 `name`，随后是零到多个原始参数片段 `delta`。`ToolInputEnd` 只关闭输入流。只有完整调用时补齐开始和结束，增量数为零。 |
| `ToolStart / ToolProgress / ToolEnd` | 进入执行前发送 `ToolStart`。工具用 `progress(summary)` 报告进度。`ToolEnd` 携带 `status`、`callId`、`name` 和可选的公开原因码 `reason`。跳过时只有 `ToolEnd`。 |
| `Custom` | 应用和插件提供非空的 `name` 和可选的 `JsonElement` 数据。框架统一补充来源、轮次和序号。 |

**模型和工具分别报告结果。** `onModel.after` 的 `status` 与 `ModelEnd.status` 采用同一套结束原因映射。`Stop`、`ToolCalls` 对应 `Completed`，`Length`、`Filtered`、`Unknown` 对应 `Incomplete`，`Error` 对应 `Failed`。若流损坏或未产生有效终态，模型阶段以 `Failed` 退出，`ModelEnd` 的结束原因为空。后续工具执行或提交失败只影响轮次和执行结果。外部取消和收集器异常继续向上传播。

**参数片段默认可见。** `ToolInputDelta.delta` 原样携带本地工具的 JSON 片段，可能包含用户输入和敏感业务数据。片段可能在模型截断或参数校验失败前就已交付。应用对日志和客户端转发负责，可按调用聚合后脱敏或直接丢弃片段。`toString()` 省略片段正文，序列化时仍需处理原字段。

模型流的每条工具调用事件都能独立标明执行方。服务商托管工具不触发本地参数或执行事件。框架不转发原始协议帧、服务商凭证、签名、私有推理、完整上下文或工具返回值。应用应检查自行提供的来源标签、进度、原因码和自定义数据。

### 上下文与应用事件

`TurnStart` 之后、`ModelStart` 之前，Loop 按加入顺序报告有效注入，再报告实际裁剪。动态指令在一次执行内只解析一次，每轮采用时都报告。`dropHistory` 只裁剪当前请求，保留的消息数包括当前输入。未通过请求检查的轮次没有上下文事件。

```kotlin
hooks {
    onExecution {
        before { it.events.progress("准备资料", completed = 0, total = 2) }
    }
    onTurn {
        before { turn ->
            val hits = index.search(turn.context.external, turn.context.execution.input.text)
            turn.addContext(hits, source = "knowledge_base")
            turn.events.emitCustom("retrieval.completed", JsonPrimitive(hits.size))
        }
    }
}
```

各阶段的 `before` 回调和 `ToolContext` 均可使用 `events`。`events.progress(...)` 总是报告执行级进度。`events.emitCustom(...)` 在模型请求冻结前属于执行级，在已开始的轮次内携带轮次编号。以上例子中，检索完成就能收到 `Custom`，即使预算随后阻止了请求。只有 `ContextInjected` 证明这些内容进入了实际发送的请求。请在当前协程中发送，避免把发送器存入共享插件。模型重试、上下文压缩和工具流式输出留待对应能力实现。

### 示例中的一次保存

```text
生成     TurnStart → ContextInjected → ModelStart
         → ToolInputStart(c1) → ToolInputDelta(c1) … → ToolInputEnd(c1)
         → ModelEnd(Completed, ToolCalls)
执行     ToolStart(c1, save_draft) → ToolEnd(Success, c1, save_draft)
提交     提交助理消息和配对结果 → TurnEnd
下一轮   TurnStart → ContextInjected → ModelStart → TextStart → TextDelta … → TextEnd
         → ModelEnd(Completed, Stop) → 提交 → TurnEnd → ExecutionEnd
```

`ToolEnd` 的四个状态中，`Success` 表示工具执行成功，`Failed` 表示已知业务错误，`Skipped` 表示未启动，`Unknown` 表示已启动但外部操作结果未知。前两者和常规跳过都会产生配对结果。未知结果会终止执行，调用方应先核对业务状态。

[OpenCode 的会话执行器](https://github.com/anomalyco/opencode/blob/v2.6.4/packages/core/src/session/runner/step.ts#L141-L190) 可以在接收模型流期间启动本地工具。Koaks 等整个模型调用确认成功后才执行本地工具。代价是工具启动稍晚，收益是即使参数已经收齐，后续截断也不会触发本地写入。

### 终态契约

| `ExecutionResult` | 触发条件 | 调用方处理 |
| --- | --- | --- |
| `Completed` | 最终回答已产生，要求的提交均成功 | `text` 为最后一轮的可见文本，`images` 汇总本次执行各轮已提交的成图，不含历史、输入和预览 |
| `Stopped` | 轮数上限、预算、运行时限或策略主动终止 | 展示停止原因和已完成操作 |
| `Incomplete` | 生成被截断、被过滤或结束原因无法识别 | 部分内容只供展示，不作为完整回复提交 |
| `Failed` | 模型、协议、插件、会话冲突、存储或未知工具结果等错误 | 检查错误类别、已执行和结果未知的调用 ID，决定是否需要核对业务状态 |

工具通过 `fail(message)` 报告确定的业务错误，Loop 会将错误结果配对后交给下一轮模型。工具抛出未处理异常时，执行以 `tool_outcome_unknown` 结束。`ExecutionResult.Failed.executedCallIds` 记录未提交轮次中已经启动的调用，`unknownCallId` 标记结果未知的调用。提交时丢失确认返回 `commit_unknown`，两类异常都不会触发自动重试。

每个结果都包含 `executionId`、已完成轮数 `completedTurns`、累计用量及其完整性。轮数只统计自身，累计用量包含后代，详见[委托边界](#委托边界)。参数校验错误可以成为一个工具结果，模型随后正常解释原因时，整次执行仍可以完成。

正常收集到末尾时，`SELF` 只收到根执行的一个 `ExecutionEnd`。`TREE` 中每个正常走到终态的执行各有一个 `ExecutionEnd`，仅根执行的终态结束整条流。`run` 只返回根执行的结果。默认按顺序收集事件，慢消费者会产生背压。消费者抛出的异常和外部取消直接传播，清理后不再发送事件，已取消的订阅者不保证收到终态。若消费者在工具执行后、本轮提交前退出，已发生的外部写入仍要通过业务系统核对。断开客户端连接是否取消 Execution 由宿主决定。首版不提供断线回放或后台托管执行。

## 插件与 Hook

### 五个生命周期

`hooks { }` 是可选的高级入口。普通调用者继续使用 `tools` 和 `limits`。这些配置与自定义插件共用同一组 Hook，Loop 负责固定调用次序，Runtime 负责会话与提交。

| DSL | 调用次数 | 进入时 | 离开时 |
| --- | --- | --- | --- |
| `onAgent` | 每个注册块随实例初始化一次 | `created` 在配置校验、冻结后触发 | 初始化成功的块在实例关闭或后续块初始化失败时逆序执行 `closed` |
| `onExecution` | 每次进入 Loop 一组，父子执行各自触发 | `before` 可检查本次身份、输入和运行条件 | `after` 看到整次执行的结果及累计用量 |
| `onTurn` | 每轮准备时一组 | `before` 检查轮数上限，组装上下文和工具 | `after` 看到本轮模型结果、全部工具结果、提交状态，或得知本轮已跳过 |
| `onModel` | 每次逻辑模型调用 | `before` 检查或替换候选请求，也可以停止 | `after` 查看阶段状态和响应，通过 `response?.usage` 读取本次用量 |
| `onTool` | 每个已校验的本地调用 | `before` 通过 `call.name`、`call.callId` 标识调用，可报告进度 | `after` 通过同一个 `call` 关联调用，查看 `status` 和可选的 `result` |

**`run()` 是调用方法，`Execution` 表示一次完整执行。** `onExecution` 与 `ExecutionContext` 共享这一生命周期。每次执行都有独立的 `executionId`，从 `ExecutionStart` 开始，正常收集到末尾时以 `ExecutionEnd(result)` 结束。`stream()` 在收集时启动执行，`run()` 内部只收集一次并返回同一个 `ExecutionResult`。

例如同一个 Agent 先用一轮回答问题，再用两轮完成一次需要调用一个工具的请求。实例只触发一次 `onAgent.created`，总计触发两组 `onExecution`、三组 `onTurn`、三组 `onModel` 和一组 `onTool`。实例关闭时触发一次 `onAgent.closed`。

### DSL 示例

下面的扩展可以直接在前面的 `editor` 声明内调用一次 `serviceHooks()`。每个阶段都可省略，单独注册 `before` 或 `after` 也有效。

```kotlin
fun AgentScope<UserContext>.serviceHooks() {
    hooks {
        onAgent {
            created { agent -> println("创建 ${agent.id}") }
            closed { agent -> println("关闭 ${agent.id}") }
        }

        onExecution {
            before { scope -> println("开始 ${scope.context.execution.ref.executionId}") }
            after { scope -> println("结束 ${scope.context.execution.ref.executionId} ${scope.status}") }
        }

        onTurn {
            before { scope -> println("准备第 ${scope.context.execution.turn} 轮") }
            after { scope -> println("第 ${scope.context.execution.turn} 轮 ${scope.commitStatus}") }
        }

        onModel {
            before { call ->
                val loaded = call.context.execution.messages.size
                val selected = call.request.messages.size
                println("已加载 $loaded 条，本轮请求包含 $selected 条")
                call.request = call.request.copy(maxOutputTokens = 2_048)
            }
            after { hook -> println("本次模型用量 ${hook.response?.usage}") }
        }

        onTool {
            before { hook -> println("调用 ${hook.call.name} (${hook.call.callId})") }
            after { hook -> println("${hook.call.name} (${hook.call.callId}) ${hook.status}") }
        }
    }
}
```

`ModelAfter.response` 在模型调用被跳过或未产生完整响应时为空。即使有响应，服务商也可能未报告 `usage`。通过 `hook.context.execution.usage` 读取执行至今已知的累计用量。

`ToolBefore.call` 和 `ToolAfter.call` 指向同一个 `ToolCallBlock`。参数尚在生成时，可通过 `ToolInputStart`、`ToolInputDelta` 和 `ToolInputEnd` 跟踪进度。

### 注册与类型约束

```kotlin
fun interface Plugin<I : Any> {
    fun install(hooks: Hooks<I>)
}

@KoaksDSL
interface Hooks<C : Any> {
    fun onAgent(block: AgentHooks.() -> Unit)
    fun onExecution(block: CallHooks<ExecutionBefore<C>, ExecutionAfter<C>>.() -> Unit)
    fun onTurn(block: CallHooks<TurnBefore<C>, TurnAfter<C>>.() -> Unit)
    fun onModel(block: CallHooks<ModelBefore<C>, ModelAfter<C>>.() -> Unit)
    fun onTool(block: CallHooks<ToolBefore<C>, ToolAfter<C>>.() -> Unit)
}

@KoaksDSL
interface AgentHooks {
    fun created(block: (AgentInfo) -> Unit)
    fun closed(block: (AgentInfo) -> Unit)
}

@KoaksDSL
interface CallHooks<B, A> {
    fun before(block: suspend (B) -> Unit)
    fun after(block: suspend (A) -> Unit)
}
```

构建 Agent 时，`agent { hooks { … } }` 和 `Plugin.install` 都向同一张注册表登记回调。注册完成后冻结。构建和关闭保持同步，`AgentInfo` 只提供只读定义信息。

- 每个 `onAgent { }` 块按注册顺序初始化。块内的 `created` 全部成功后，该块的 `closed` 才加入清理列表。只注册 `closed` 的块在执行到该块时生效。
- 某个块初始化失败时，立即停止构建并逆序清理此前已成功的块。失败块自行释放它在初始化途中取得的资源。需要独立清理的资源可分别注册在不同块中。
- 首次 `close()` 逆序执行所有已登记的清理回调。即使一个回调抛出异常，其余回调也会继续执行。构建失败时保留原始初始化异常，正常关闭时保留首个清理异常，其余异常通过 `suppressed` 关联。重复关闭不会再次执行回调。

执行期回调均可挂起。每次执行创建独立的回调上下文。插件可通过 `select` 为每次执行创建独立的输入对象来保存计数器等临时状态。回调函数可被多个协程并发调用，不能把请求数据写在插件共享字段里。

- **`before` 按阶段提供操作**。上下文只开放当前阶段能做的操作。`onExecution.before` 可用 `stop(reason)` 结束运行。`onTurn.before` 还可用 `addContext`、`bindTool` 组装请求。模型阶段可替换本次 `call.request` 或停止。工具阶段可以读取已校验的调用，使用 `events` 报告进度。
- **`after` 只读**。它可以查看本阶段的状态、耗时和结果，不能重写已发出的增量或撤销提交。监听逐块文本和推理内容用 `AgentEvent`。`onModel.after` 不接收可被重复收集的 `Flow`。
- **多个回调按嵌套顺序执行**。同阶段的自定义回调按声明顺序登记。执行时正序进入、逆序退出，例如 `A.before → B.before → 操作 → B.after → A.after`。只注册 `after` 的块也参与此顺序。普通模型 Hook 的最后一次赋值生效，内置预算策略最后执行，模型上限仍由 ai-api 解析。
- **各阶段解释自己的结果**。`HookChain` 负责调度、停止、取消和逆序清理。执行、轮次、模型和工具各自提供状态映射。[请求 Hook 示例](../examples/src/main/kotlin/examples/RequestHooks.kt) 可用 `./gradlew -q :examples:runRequestHooks --args=--truncated` 模拟输出截断，观察 `onModel.after` 和执行结果同时报告 `Incomplete`。
- **只有进入过的块才执行 `after`**。进入一个块时先登记对应的 `after`。停止或异常会跳过尚未进入的块。停止发生在发送模型请求之前时，已进入的 `onTurn` 和 `onModel` 以 `Skipped` 退出。
- **失败与取消也会触发 `after`**。`before` 抛出未处理异常时终止运行。已进入的块在退出时按实际状态调用一次 `after`，包括 `Failed` 和 `Cancelled`。取消时只做限时清理，完成后继续传播取消。`after` 的非取消异常由宿主记录，不能覆盖原结果或导致重试。对外事件接收者已取消时，无须向它补发结束事件。

### 本地工具执行

1. 模型流完整结束后，Loop 先校验整批调用 ID 和结束原因，再按模型给出的顺序处理本地调用。服务商执行的调用及其结果留在助理消息中。
2. `ToolDispatcher` 按本轮绑定表查找工具并解码完整参数。工具不存在或参数无效时，发出 `ToolEnd(Skipped)` 并回填同一 `callId` 的错误结果，跳过该次工具 Hook。
3. 参数有效时，`TurnState` 保存当前调用。所有 `onTool.before` 正常返回后，框架发送 `ToolStart` 并调用执行器。工具可以通过 `progress` 报告进度。
4. 工具正常返回或用 `fail(message)` 报告业务错误时，框架发出 `ToolEnd` 并将配对结果提供给 `onTool.after`。调用未执行完或发生未处理异常时，`after` 的 `result` 为空。逆序退出后清空本次调用和结果，避免下一次调用读到旧数据。
5. `onTool.before` 抛出普通异常时，工具不会启动，框架报告 `ToolEnd(Skipped, hook_failed)` 并终止本轮。协程取消和事件接收器异常原样传播。

### 插件如何复用 Hook

框架定义 `ExecutionContext`，应用定义 `C`，插件声明需要的输入 `I`，DSL 用选择函数 `(C) -> I` 连接两者。应用直接声明的 `hooks { }` 读取 `AgentContext<C>`。注册插件时，DSL 为插件回调提供 `AgentContext<I>`，共享只读的 `execution`，`external` 只包含选出的值。选择函数在每次执行内求值，结果不会缓存到 Agent 上。

选择函数只限制插件收到的 `external`。进程内插件依然可以读取本次运行的消息和模型请求，宿主应只加载有权访问这些数据的插件。

例如 `limits { maxTurns = 4 }` 只需要框架的计数，因此轮数限制插件接收 `Unit`，可以直接用于任意业务类型。

```kotlin
internal fun turnLimit(max: Int) = Plugin<Unit> { hooks ->
    hooks.onTurn {
        before { turn ->
            if (turn.context.execution.completedTurns >= max) turn.stop("turn_limit")
        }
    }
}
```

检索插件需要一个字符串作为知识库分区。调用者写 `knowledgeBase(handbook) { it.tenantId }`，就能把租户 ID 绑定给插件。另一个应用可以选择自己的组织 ID。两者复用同一份插件，检索结果只加入本轮请求。

```kotlin
fun interface KnowledgeBase {
    suspend fun search(namespace: String, query: String): List<String>
}

private fun retrieval(index: KnowledgeBase) = Plugin<String> { hooks ->
    hooks.onTurn {
        before { turn ->
            val context = turn.context
            turn.addContext(index.search(context.external, context.execution.input.text))
        }
    }
}

fun <C : Any> AgentScope<C>.knowledgeBase(
    index: KnowledgeBase,
    namespace: (C) -> String
) {
    plugin(retrieval(index), select = namespace)
}
```

### 内置能力与顺序

- 构建时收集静态指令和工具定义。每次执行解析一次动态指令。每轮先检查轮数上限，再按声明顺序运行内容扩展，最后校验和冻结工具表。
- `agent` 模块通过内置插件执行 `limits.maxTurns` 限制。最后一轮仍执行通过校验的工具并提交结果。若还需请求模型，下一次 `onTurn.before` 以 `turn_limit` 停止运行。直接使用 Framework 时由宿主注册限制插件。
- Token 预算插件在 `onModel.before` 从 `maxTotalTokens` 扣除已知累计用量和可选的 `estimateInputTokens(request)` 估算值，收紧模型输出上限。余额用尽时以 `token_limit` 停止。缺少估算或用量时默认只提供软限制，`strict = true` 时以 `usage_unknown` 停止。只要有一轮用量未知，`usageComplete` 就保持为 `false`。运行时限由 Runtime 对整次执行施加。
- 首版不自动重放已产生可见输出的模型请求，也不自动重试写工具。业务错误可作为工具结果交给模型处理，后续各轮继续受预算约束。

### 行业实践与 Koaks 的取舍

- [Pi Agent Core](https://github.com/earendil-works/pi/blob/main/packages/agent/README.md#event-flow) 用 `agent_start / agent_end` 包围一次底层执行，`turn_start / turn_end` 包围一轮模型生成与工具处理。[Pi 扩展](https://docs.pi.dev/latest/extensions) 还提供 `agent_settled`，用于观察重试或排队的后续工作处理完毕的时刻。Koaks 已把 `onAgent` 留给实例生命周期，单轮迭代使用 `onTurn`。
- [OpenCode 2.6.4 的执行事件](https://github.com/anomalyco/opencode/blob/v2.6.4/packages/schema/src/session-event.ts#L244-L264) 使用 `session.execution.started / succeeded / failed / interrupted`，[步骤事件](https://github.com/anomalyco/opencode/blob/v2.6.4/packages/schema/src/session-event.ts#L333-L406) 使用 `session.step.*`。[一次 execution 可以继续处理执行中到达的工作](https://github.com/anomalyco/opencode/blob/v2.6.4/packages/core/src/session/run-coordinator.ts#L37-L44)。OpenCode 的步骤对应 Koaks 的 Turn。Koaks 的一次 `run()` 调用或一次 `stream()` 收集启动一个根执行，可以在其中委托子 Agent。
- OpenCode 的插件还可以通过 [`experimental.step`](https://github.com/anomalyco/opencode/blob/v2.6.4/packages/core/src/session/runner/llm.ts#L269-L281) 和 [`model.request`](https://github.com/anomalyco/opencode/blob/v2.6.4/packages/core/src/session/model-request.ts#L572-L585) 参与处理。插件通过[订阅执行事件](https://github.com/anomalyco/opencode/blob/v2.6.4/packages/core/src/plugin/goal.ts#L340-L348)观察整个执行过程。Koaks 的 `onExecution`、`onModel` 是可干预执行的 Hook，调用者通过独立的 `AgentEvent` 观察结果。
- [AI SDK 的 ToolLoopAgent](https://ai-sdk.dev/docs/reference/ai-sdk-core/tool-loop-agent) 分开描述步骤、模型调用和工具执行。Koaks 将 Runtime 提交结果纳入 `onTurn.after`。`onModel.after` 在模型流结束时执行一次，工具处理和提交仍由本轮继续完成。
- [OpenAI Agents SDK](https://openai.github.io/openai-agents-python/ref/lifecycle/) 的 `on_agent_start` 发生在调用 Agent 时。Koaks 的 `onAgent.created` 在实例构建时触发，每次调用另有独立的 `onExecution`。

## 子 Agent

**子 Agent 是通过工具调用接收委托的普通 Agent。** 同一个 Agent 可以单独调用，也可以被多个父 Agent 复用。每次委托都有独立的 Execution。子 Agent 汇报后，父 Agent 可以在同一次根执行中沿用临时子会话继续追问。

### 声明与调用

```kotlin
val researcher = agent {
    id = "researcher"
    model = llm
    instructions = "从给定的材料中提取事实，标出缺失的依据。"
}

val writer = agent {
    id = "writer"
    model = llm
    instructions = "将给定的事实整理成简短的周报。"
}

val manager = agent {
    id = "manager"
    model = llm
    instructions = "先委托核对事实，再将核对结果交给撰稿助手。"

    subAgents {
        agent(researcher, "核对材料中的事实")
        agent(writer, "根据核对结果撰写周报")
    }
}

val report = manager.run("本周修复了 3 个缺陷，新增了 8 项测试。请生成周报。")
```

`subAgents { }` 中的名称来自子 Agent 的 `id`，描述帮助模型选择委托对象。注册时要求 ID 非空且在同一父级下唯一。子 Agent 可以继续声明自己的 `subAgents`。应用负责关闭它创建的实例，单次委托结束时只释放该次执行的资源。

示例中的子 Agent 都使用 `Unit`。有业务上下文时，注册方通过选择函数 `(C) -> I` 显式提供子 Agent 的 `external`。例如父类型为 `UserContext`、子类型为 `Agent<String>` 时，写作 `agent(translator, "翻译周报") { it.language }`。委托参数不能指定调用方身份。

### 临时子会话与连续追问

**省略 `sessionId` 开始新对话，传回上次工具返回的 `sessionId` 继续原对话。** 两种调用都使用 `subagent` 工具。应用仍然只需声明 `subAgents { }`，以下输入和成功结果由插件负责。

```kotlin
@Serializable
internal data class SubAgentInput(
    val agent: String,
    val task: String,
    val sessionId: String? = null
)

@Serializable
internal data class SubAgentResult(val sessionId: String, val result: String)
```

例如，`manager` 先让 `researcher` 核对周报材料。

```json
{"agent":"researcher","task":"核对材料：修复了 3 个缺陷，新增了 8 项测试。"}
```

Runtime 创建临时子会话 `sub-001`。子执行 B 完成后，插件将以下 JSON 编码为工具结果文本，父模型在下一轮即可读到。

```json
{"sessionId":"sub-001","result":"修复 3 个缺陷，新增 8 项测试。材料未提及测试结果。"}
```

父模型决定追问，沿用刚才的 ID。

```json
{"agent":"researcher","sessionId":"sub-001","task":"能否根据刚才的材料写成「8 项测试全部通过」？"}
```

Runtime 启动子执行 C。C 的 `onExecution.before` 放行后，`history()` 读取 B 已提交的任务、回答及配对工具结果，再追加本次追问。子 Agent 可以据此回答「只能确认新增了 8 项测试，无法确认是否全部通过」。若父模型再次省略 ID，即使目标仍为 `researcher`，也会得到另一段空白对话。

| 父执行 A 发出的委托 | 子 `agentId` | 子 `sessionId` | 子 `executionId` | `source.parent` |
| --- | --- | --- | --- | --- |
| 第 1 轮首次核对 | researcher | sub-001 | B | `ParentExecution("A", 1, "c1")` |
| 第 2 轮追问 | researcher | sub-001 | C | `ParentExecution("A", 2, "c2")` |
| 第 3 轮另起任务 | researcher | sub-002 | D | `ParentExecution("A", 3, "c3")` |

B 和 C 都由 A 直接发起。C 复用 B 的会话历史，轮数、事件序号和执行期插件状态重新开始。已计入父预算的用量不重复累加，追问产生的新用量继续计入父预算。

### 一次委托如何执行

1. `agent` 模块的 `SubAgentPlugin` 在 `onTurn.before` 绑定该工具。Schema 将 `agent` 限定为本轮允许的 ID，执行前再按本轮冻结的绑定表校验目标与任务。与其他工具重名时沿用现有的冲突规则。
2. 每次委托都重新校验参数。若传入非空的 `sessionId`，Runtime 还要核对[子会话归属](#临时子会话的存储与释放)。校验通过后父 Loop 触发 `onTool.before`。无效调用不创建子会话或子执行。
3. 父工具启动后，Runtime 新建或占用指定的临时子会话，分配新的 `executionId`，将实际的子会话 ID 写入 `ExecutionRef.sessionId`。从本次父工具调用构造 `ExecutionRef.parent`，传递事件接收器和取消信号。父协程挂起等待，子执行独立触发各阶段 Hook。复用实例不会再次触发 `onAgent.created`。
4. 子执行退出时释放会话占用，保留已提交的子会话历史。插件把 `SubAgentResult` 或可回传的错误作为本次 `callId` 的工具结果。父 Loop 按原有规则提交本轮并决定是否继续。Framework 无需识别工具名或维护第二套循环。

### 观察执行树

应用要查看子任务进度时，直接用下面的 `stream` 调用替代上面的 `run`。对同一个任务只收集一次。

```kotlin
manager.stream("本周修复了 3 个缺陷，新增了 8 项测试。请生成周报。", scope = EventScope.TREE).collect { event ->
    val source = event.source
    val label = "${source.agentId}/${source.sessionId ?: "-"}/${source.executionId}"
    when (val part = event.payload) {
        is TextDelta -> println("[$label] ${part.text}")
        is ReasoningDelta -> println("[$label] 公开推理 ${part.text}")
        is ExecutionEnd -> {
            if (source.parent == null) showResult(part.result)
            else println("[$label] 子任务结束")
        }
        else -> Unit
    }
}
```

延续上面的例子，`TREE` 的接收者可以按 `source.sessionId` 把 B 和 C 显示在同一段子对话中，按 `source.executionId` 区分两次委托。下表节选首次委托和追问的事件，省略了部分内容块和轮次事件。

| 来源 | `seq` | 事件 | `SELF` | `TREE` |
| --- | --- | --- | --- | --- |
| manager / A | 1 | `ExecutionStart` | 可见 | 可见 |
| manager / A | 7 | `ToolStart(c1, "subagent")` | 可见 | 可见 |
| researcher / B | 1 | `ExecutionStart` | 隐藏 | 可见 |
| researcher / B | 5 | `TextDelta` | 隐藏 | 可见 |
| researcher / B | 9 | `ExecutionEnd` | 隐藏 | 可见 |
| manager / A | 8 | `ToolEnd(Success, c1, "subagent")` | 可见 | 可见 |
| manager / A | 15 | `ToolStart(c2, "subagent")` | 可见 | 可见 |
| researcher / C | 1 | `ExecutionStart` | 隐藏 | 可见 |
| researcher / C | 9 | `ExecutionEnd` | 隐藏 | 可见 |
| manager / A | 16 | `ToolEnd(Success, c2, "subagent")` | 可见 | 可见 |
| manager / A | … | `ExecutionEnd` | 可见 | 可见 |

Runtime 在同一次子执行中取得结果并按观察范围转发事件。`TREE` 中每条公开事件都保留原始 `source`、`turn` 和 `seq`，向根调用的接收者交付一次。嵌套委托只记录直接父调用，沿 `parent.executionId` 即可还原树。转发不重新编号、不包装为另一种载荷，也不再次收集子 Agent 的冷流。首版无需全局 EventBus 或额外的 `traceId`。

**观察范围与模型上下文分开。** `TREE` 仍遵守公开事件的脱敏规则。父模型只收到委托工具的结果，子执行的增量、推理、内部工具记录和 `external` 不自动进入父模型请求或父会话历史。

### 委托边界

| 边界 | 首版约定 |
| --- | --- |
| 上下文与会话 | 子执行使用自己的模型、指令、工具和 Skill，仅加载指定子会话已提交的历史。首次委托和追问都不继承父历史或占用父会话 |
| 生命周期 | 采用结构化并发，按工具顺序串行等待。父执行取消时向下取消所有在途委托，清理后继续传播取消。子执行的截止时间不能晚于父级 |
| 深度与轮数 | 根深度为 0，每次委托加 1。建议 `subAgents` 中的 `maxDepth` 默认为 2，允许两层后代，子级只能收紧剩余深度。超限时在启动前拒绝，不能通过递归重置深度。每个执行独立计算 `maxTurns` |
| 用量 | 各自的 `TurnEnd.usage` 只计本轮模型用量。子树用量逐级计入父预算，子调用也受祖先剩余预算约束。根 `ExecutionEnd` 已含全部后代，调用者不能再累加子终态。任一层用量缺失时，向上标记统计不完整 |
| 失败 | 子执行 `Stopped`、`Incomplete` 或可恢复的 `Failed` 转成可配对的工具错误，父模型可据此继续。外部取消和结果未知的写操作不能当作普通工具错误重试，沿用整次执行的终止规则 |

## 存储与恢复

### 最小存储契约

```kotlin
interface SessionStore {
    suspend fun load(key: SessionKey): SessionState?

    suspend fun append(
        key: SessionKey,
        expectedVersion: Long,
        turn: CommittedTurn
    ): CommitResult
}
```

`AgentRuntime()` 默认使用 `InMemorySessionStore`，面向测试和单进程。服务端建议显式注入由应用管理的 Runtime。MySQL 等外部适配器实现相同契约。首次读取返回空时以版本 0 开始。成功写入返回 `Committed(newVersion)`，版本不符返回 `Conflict`，存储不可用时报告持久化错误。

| 数据 | 必需字段 |
| --- | --- |
| `SessionState` | 格式版本 `schemaVersion`、并发版本 `version`、按提交顺序排列的 `CommittedTurn` 列表、插件状态 |
| `CommittedTurn` | `executionId`、轮次编号 `turn`、首次提交时的用户输入、本轮完整助理输出、配对的工具结果、提供方续接数据、插件状态变更 |
| 插件状态 | 稳定的插件 ID、插件格式版本、可序列化载荷 |

**提交单位是完整的 Turn。** 每次执行的第一轮把本次输入和本轮响应一起提交。后续各轮只追加新增内容。调用与结果成对写入，插件状态和版本在同一次原子操作中更新。无会话时以同样的顺序更新 Execution 的工作副本，结束后释放。

例如会话从版本 7 开始，第一轮成功保存草稿，版本变为 8。第二轮生成回答时网络中断，版本停留在 8。后续访问可以看见保存操作和结果，不能把未完成的回答当作已提交内容。收到新的用户输入时开启新的 Execution，不自动重新执行保存。

### 临时子会话的存储与释放

**临时子会话的生命周期由根执行管理。** 首次启动委托时，Runtime 为当前根执行创建独立的 `InMemorySessionStore`，所有子执行复用它的 `load` 和 `append`。即使根调用省略了 `sessionId`，或应用配置了 MySQL，子会话仍只存在于本次根执行的内存中。无需给公共 `SessionStore` 增加删除接口。

- **创建**。输入的 `sessionId` 缺省或为 `null` 时，Runtime 生成新的不透明 ID，绑定当前根执行、调用方归属、直接父级和已注册的目标 Agent。根 Agent 创建的子会话归该根执行所有，嵌套委托创建的子会话归直接父会话所有。无根会话时，Runtime 为本次根执行分配私有归属，应用无需提供 `sessionScope`。
- **追问**。只在当前根执行的临时存储中解析 ID，核对上述绑定后才能读取历史。空白、未知、过期或归属不匹配的 ID 统一返回可配对的无效会话错误，不透露会话是否存在，不自动新建，也不回退到应用的会话存储。正在使用的子会话返回 `session_busy`，不向在途执行追加输入。
- **提交**。子执行按自身的会话版本提交。追问从最新已提交版本继续，未提交的输出不进入历史。父会话只按工具契约记录委托请求和配对结果。即使旧 ID 留在父会话的工具记录中，也不能在新的根执行中使用。
- **释放**。子执行结束只释放本次占用。根执行完成、停止、失败或取消时，Runtime 在 `finally` 中等待在途子任务退出，释放整棵树的临时存储、归属记录和会话占用。收集者提前退出也走同一路径。重启或再次收集冷流都无法恢复旧子会话。

### 并发、重试与外部写操作

| 场景 | 默认处理 |
| --- | --- |
| 不同 `SessionKey` | 可并发执行。应用可在 Runtime 外限制总并发 |
| 同一 Runtime 中同一会话正在执行 | 新请求收到 `ExecutionStart` 和携带 `Failed` 的 `ExecutionEnd`，原因为 `session_busy`。不进入 Loop、不排队。只有占用成功的执行负责在退出时释放会话 |
| 不同进程基于同一版本提交 | 存储原子比较版本。一个成功，另一个得到 `CommitStatus.Conflict`，执行以 `session_conflict` 失败。禁止直接重跑整次执行 |
| 已知工具写入成功，历史提交失败 | 返回已执行的调用 ID 和提交错误。应用可向业务系统核对结果 |
| 工具写入或数据库提交时失去连接 | 标记结果未知。根据业务操作标识或 `(SessionKey, executionId, turn)` 核对后再决定是否补偿 |

MySQL 实现可以用会话版本行和轮次表，在短事务内比较版本、追加一条 `CommittedTurn`、更新插件状态。为 `(SessionKey, executionId, turn)` 建唯一约束。等待模型或工具返回期间不占用数据库事务。

**版本检查只能防止历史被覆盖。** 两个进程可能在提交前都执行了外部工具。涉及外部写入的多实例服务应按会话安排单个执行者，或由业务系统使用跨请求稳定的操作标识实现幂等。每次执行都会生成新的 `executionId`，不能单靠它消除客户端重试产生的重复写入。

### 运行中追加消息（后续扩展）

首版支持子任务汇报后再追问，每次追问都会启动新的子执行，无需 Inbox。对同一个会话再次调用 `run()` 或收集 `stream()`，不会向正在执行的任务追加消息。

需要支持中途补充或排队时，再由 Runtime 引入 **Inbox** 和 **ExecutionCoordinator**。Inbox 按完整的 `SessionKey` 接收、保存和投递待处理输入。Coordinator 决定唤醒当前执行还是等会话空闲后启动下一次执行。待处理输入在实际投递前不进入模型可见的历史。

**Framework 定义可以接收新输入的时机。** 例如，第一轮读取文件时，用户补充「只给测试命令」。若采用中途补充策略，Loop 在第一轮提交后、下一轮组装请求前通过回调获取补充消息。若采用排队策略，Runtime 等当前执行结束后再发起独立的 Execution。两种策略都不能修改已经发出的模型请求，也不能撤销已开始的工具操作。

### 序列化范围

持久化格式使用独立的、带版本号的数据类型，通过 `kotlinx.serialization` 编解码。加载时先校验版本，再执行显式迁移。无法识别的必要状态会阻止恢复。插件升级自行迁移对应的载荷。

根会话快照只保存可继续对话的已提交数据。临时子会话的历史和归属记录、模型客户端、Lambda、协程、用户身份凭证、临时检索片段和逐字事件都不进入快照。服务重启后重新构建 Agent，认证新请求，读取 SessionState 并恢复根会话历史。跨进程从某个工具执行点恢复，需要额外的持久化执行记录，留给后续版本。

## 实现与验收

### 建议实现顺序

1. **验证模型契约**时，先在 `ai-api` 编写脚本化模型和统一契约测试。用 Chat Completions、Responses、Messages 的脱敏协议样例验证文本、工具调用、截断和续接，再接入 HTTP。
2. **打通最小执行路径**时，验证五个生命周期的 Hook、单个 Loop、事件和结果。用假的保存工具跑通「请求调用 → 参数校验 → 工具结果 → 提交 → 最终回答」。
3. **接入服务端**时，实现无状态 `Agent<C>`、DSL、每次运行的上下文、内存 Runtime、会话归属和版本提交。让同一个 Agent 并发服务多个请求。
4. **验证子 Agent** 时，用脚本化父子模型跑通首次委托、沿用子会话追问和另起任务，验证事件来源、结果回填、会话隔离和退出清理。
5. **验证持久化**时，为外部存储复用同一套契约测试，验证多进程竞争、异常恢复与会话格式迁移。

### 验收用例

所有验收用例均在 JVM 上运行。

| 用例 | 必须满足 |
| --- | --- |
| 跨模块嵌套 DSL | 在 `agent { }` 中可以配置模型、工具和 Hook。编译器拒绝从这些内层块隐式修改外层 Agent 的 `instructions` |
| 重复收集同一个冷流 | 每次收集获得独立的 `executionId`，本次执行的 Hook、事件、结果和已提交轮次共用该 ID |
| 跨模块使用实验性 API | 普通 Kotlin 调用方直接使用带标记的声明时编译失败，显式 `@OptIn` 后编译通过 |
| 最小 Agent 且无工具 | 只有一次模型调用，文本不重复，Execution 只有一个终态 |
| 分别用 `run` 和 `stream` 执行同一脚本化场景 | 每种方式各启动一次 Execution，写工具各执行一次。`run` 返回值和流中 `ExecutionEnd.result` 的业务结果一致 |
| 创建 `stream` 后暂不收集，再收集一次 | 收集前不执行，单次收集同时收到增量与唯一的 `ExecutionEnd` |
| 独立运行 Framework | 仅用脚本化模型和三个回调即可验证 Loop。`onExecution.before` 主动停止时，历史读取、模型调用和提交次数均为零 |
| 同一 Runtime 内两个请求争用同一 `SessionKey` | 后来的请求以 `session_busy` 结束，不触发执行 Hook，也不释放前一个请求的占用。前一个请求完成或取消后可再次进入 |
| 同一份协议样例分别驱动 `stream` 和 `generate` | 两次独立测试各请求一次，流终态与直接返回值的消息、停止原因和用量一致 |
| 适配器只提供流式实现，交错发送文本、推理摘要和工具调用 | 接口默认的 `generate` 只收集一次。没有最终全文时 `TextEnd` 和 `ReasoningEnd` 带回累积值，显式空串可以覆盖增量，最终消息保留各块首次出现的顺序 |
| 交错文本块、仅有完整值的块、末帧纠正内容 | 按块 ID 更新，保留块顺序。展示值与最后确认值相同，无重复追加 |
| 同一条消息混合文字、图片、文档，随后调用工具并重载会话 | 输入顺序不变，附件只随原消息保存一次，事件不直接转发用户消息或附件 |
| 图片预览、最终输出项和整次响应均到达 | 只保存一份成图。截断和断流时不能把预览当成成图 |
| 服务商读取视频 | 读取结果与调用配对，同名本地工具不会执行，公开事件不含视频帧 |
| 参数结束后模型返回 `Length` | 能看到本地 `ToolInputEnd` 和 `ModelEnd(Incomplete, Length)`，没有工具执行或提交 |
| 服务商已执行工具 | 助理消息保留配对结果，不触发本地工具 Hook 或执行器，不重复回填 |
| 已知缓存与推理明细的用量帧 | 明细不重复计费，每轮与整次运行各自只结算一次 |
| 一个客户端创建多个模型 | 公开服务商 ID 与协议分开，各模型的限制与能力独立。构建后修改原集合不会影响模型。元数据不含凭证和地址 |
| 模型默认强度、请求覆盖和逐轮调整 | 三种协议按各自字段发送。设置为 `null` 恢复模型默认值，单独调整强度不影响输出额度、其他执行或下一轮 |
| 请求准备、预算和上下文策略 | 读取元数据、调用 `prepare` 均无 I/O。预算策略只估算改写后的输入，余额耗尽时停止。冻结快照与实际 HTTP 请求的参数一致 |
| 多个模型 Hook 替换请求 | 下一个回调读到上一个回调留下的请求。先设置 512 再设置 2048，写在一个或两个 Hook 中得到相同结果。最终受预算和模型上限约束。下轮和会话仍使用原始对话 |
| 模型 Hook 替换工具声明 | 修改请求中的声明不改变本轮绑定表。调用未绑定的工具返回 `unknown_tool`，不会触发工具 Hook 或执行器 |
| 最终请求超出模型声明的能力 | 返回 `unsupported_input`，`execution.request` 为空，无模型事件、工具执行或会话提交 |
| 输出上限继承和收紧 | 三种协议均沿用模型上限，较小的请求值只影响本次。无可用上限时，Chat Completions 和 Responses 省略该字段，Messages 在发送前拒绝请求 |
| 监听公开事件 | `ToolInputDelta.delta` 默认保留本地参数原文。工具返回值、托管参数、私有续接数据和服务商凭证不进入公开事件 |
| 本地工具的完整参数与分片有差异 | `ToolCallEnd` 的参数进入消息。其后再收到同一调用的分片时拒绝该协议流 |
| 无效参数进入最终消息 | 保留调用 ID 和空输入，按 `invalid_input` 跳过，工具 Hook 与写入次数均为零 |
| 工具分片更换执行方 | `ai-api` 在交付该分片前拒绝协议流，不向应用泄露托管工具输入 |
| 单独转换一个工具调用事件 | 相同事件反复转换结果一致。只凭当前事件即可过滤托管输入，转换器不维护调用表 |
| 对照模型与 Agent 事件 | 一轮只有一个 `ModelEvent.End`。模型事件映射不分配序号，不重复派发工具，观察两层事件只收集一次 |
| 适配器只给出完整调用 | `stream` 与 `generate` 各自交付一次 `ToolCallStart / ToolCallEnd`，不合成增量。本地调用映射出一对 `ToolInputStart / ToolInputEnd`，托管调用没有公开工具事件 |
| 多次注入和裁剪后放行或停止 | 先跳过 4 条再跳过 2 条，最终只报告 2 条及最后一次的理由。最后设为 0 时恢复全部历史且无裁剪事件。停止时没有轮次或上下文事件 |
| 模型阶段正常返回响应 | 六种结束原因下 `onModel.after` 和 `ModelEnd` 的状态一致，截断和模型报错均不会计为成功 |
| 读取多模态输入 | `execution.input` 保留原始消息及图文顺序。`execution.input.text` 只拼接文本块，纯图片输入返回空字符串 |
| 多个生命周期块初始化或关闭失败 | 初始化失败只清理此前成功的块。关闭失败继续逆序清理，原始异常及后续异常均可追踪，重复关闭不重试 |
| 插件和工具报告进度与自定义事件 | 共用本次执行的递增序号。执行级进度轮次为空，工具进度按调用关联，收集器异常原样传播 |
| 同一实例调用一次 `run()`，再创建并收集一次 `stream()`，关闭两次 | `created` 和 `closed` 各一次，`onExecution` 共两组。创建冷流不触发执行，`run()` 内部收集不重复触发 |
| `maxTurns = 2`，第一轮调用两个工具，第二轮返回文本 | 两组 `onTurn`、两组 `onModel`、两组 `onTool`。第一轮的模型回调先退出，两个工具处理和提交均完成后才退出该轮。最终 `completedTurns` 为 2 |
| A、B、C 三个回调，B 在进入时停止 | 依次执行 A.before、B.before、B.after、A.after。C 不进入，实际操作不执行 |
| 同一轮多个本地工具调用 | 每次 `onTool.before` 和 `after` 看到对应调用，结果按调用顺序配对。后一个回调失败时不能读到上一次的结果 |
| `onTool.before` 抛出异常 | 本次调用以 `ToolEnd(Skipped, hook_failed)` 结束，本轮失败，工具执行零次 |
| 收集器在参数增量、模型结束或 `ToolStart` 时抛出异常 | 原异常传给调用方，不再发送事件，不启动该工具 |
| 同一个 Agent 并发服务两个同名会话的租户 | 历史、工具绑定、动态指令、轮数和用量互不串用 |
| 自定义 Hook 加入临时检索片段 | 补充内容只改变模型请求。工具能读到本轮冻结的请求，历史和之前的消息快照保持不变 |
| 上一轮成功，下一轮在检查阶段停止 | 新一轮的 `execution.request` 为空，不能读到上一轮的请求。没有新的 `TurnStart` 或 `TurnEnd`，`completedTurns` 保持不变 |
| 两种业务上下文复用同一个检索插件 | 各自的选择函数提供分区 ID，插件的 `context.external` 类型始终为 `String`，`context.execution.ref.executionId` 与本次调用一致 |
| 两次执行复用会话 | 动态指令每次求值一次，轮数重置，已提交历史可见 |
| 同一会话先收集一次 `stream()` 再调用一次 `run()` | 两次执行的 `executionId` 不同。每次执行的 Hook 上下文、事件、最终结果与所有已提交轮次使用同一个 `executionId` |
| 同一会话连续请求三次，第二次包含两轮 | 第三次请求默认包含前两次的完整对话，包括第二次的工具调用、配对结果和最终回答。当前执行从第 1 轮开始 |
| 同一用户不传根会话 ID 连续调用 | 不加载上次请求的消息，不写入应用的会话存储。本次根执行内仍可复用临时子会话 |
| DSL 声明顺序变化、重复配置 | 独立块调换顺序行为不变，冲突的单值配置在构建时失败 |
| 两个工具调用的分片交错 | 分片不串联，调用与结果配对，按响应顺序执行 |
| 参数完整后发生截断、断流或重复终态 | 工具 Hook 和工具执行均为零，本轮未提交 |
| 在 `onTool.before` 挂起时取消 | 工具、Turn、Execution 已进入的回调按内到外以 `Cancelled` 退出，释放会话占用，取消继续传播 |
| 最后一轮请求工具、用量缺失 | 不额外发起越界模型调用。下一次 `onTurn` 以 `Skipped` 退出，停止原因是 `turn_limit`，未知用量不按零结算 |
| 两个写入者使用相同版本 | 最多一个提交成功，冲突不会触发自动重跑 |
| 工具成功后提交失败 | `onTool.after` 报告执行成功，`onTurn.after` 报告提交失败，Execution 失败且已执行的调用可核对 |
| 新进程加载旧会话 | 还原历史和插件数据，使用新请求的身份和业务上下文，不自动恢复在途操作 |

### 子 Agent 验收用例

| 用例 | 必须满足 |
| --- | --- |
| 用同一份脚本分别测试 `run`、`SELF`、`TREE` | 每次只执行一次委托，父模型收到同一份工具结果。`run` 只返回根结果，`SELF` 只显示根事件，`TREE` 中子终态先于对应的父 `ToolEnd`，根终态最后到达 |
| 两次委托同一子 Agent 都省略 `sessionId` | 返回两个不同的子会话 ID，第二次看不到第一次的历史。即使根执行没有会话，两次也互相隔离 |
| 子任务汇报后带回同一 ID 追问 | 子模型能看到上次已提交的任务与回答。两次 `source.sessionId` 相同，`executionId` 不同，各自的 `seq` 和轮次从 1 开始，`parent` 指向各自的父工具调用。执行期插件状态不复用 |
| 引用其他租户、根执行、父级或目标 Agent 的子会话，或使用未知 ID | 拒绝访问，不读取历史、不调用子模型、不自动新建。合法的原会话不受影响 |
| 根执行结束、失败、取消或收集者提前退出 | 在途任务退出，临时存储和占用全部释放。即使下次请求使用同一个根会话 ID，也无法用旧子会话 ID 追问 |
| 追问时目标子会话仍被占用或上一轮未提交 | 忙时返回 `session_busy`，不插入消息。占用释放后仅能读取已提交的历史 |
| A 委托 B，B 委托 C，最大深度为 2 | C 的直接父级是 B，根收集者只收到一份 C 的公开事件。C 再委托时被拒绝，不产生额外的 `ExecutionStart` |
| 父执行有会话，子执行需要业务数据 | 子执行只获得显式映射的 `external`，不加载父会话。父会话仅保存委托调用及配对结果，不保存子执行的内部消息 |
| 委托目标未注册或参数无效 | 跳过调用并返回配对错误，不启动子执行 |
| 子执行失败或父执行被取消 | 可恢复失败回填一次工具错误。取消时终止在途子执行，释放会话占用，不补发成功结果或启动下一轮 |
| 父模型共用 100 Token，子模型共用 40 Token | 根执行累计 140 Token，子执行累计 40 Token。若子模型用量未知，根执行标记用量不完整 |

**首版范围**　先交付最小执行路径和内存实现，再支持串行子 Agent 委托和同一根执行内的临时子会话追问。MySQL、检索、MCP 和文件型 Skill 可以独立接入。后台子任务、跨请求保留子会话、平级多 Agent 协作、Inbox、独立执行调度器、并行工具、通用重试链和事件回放留待后续。

### 设计参考

[Open Responses](https://www.openresponses.org/specification) 提供了有序输出项和语义事件的参考。[AI SDK 的循环控制](https://ai-sdk.dev/docs/agents/loop-control) 展示了逐步准备请求与停止判断。[OpenAI Agents SDK](https://openai.github.io/openai-agents-python/streaming/) 区分最后一个可见增量和运行完成。[Pi 的 Loop](https://github.com/earendil-works/pi/blob/main/packages/agent/src/agent-loop.ts) 展示了如何将循环与调用方状态分开。Koaks 面向多租户服务，跨请求状态由 Runtime 管理，Agent 可以共享。
