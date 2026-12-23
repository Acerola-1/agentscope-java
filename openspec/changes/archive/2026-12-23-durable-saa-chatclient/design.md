# Design: `durable-saa-chatclient`（模块基座 + Spring AI 公共层 + `ChatClient` 适配）

## Context

详见 `proposal.md` 的背景与三阶段串联路线。本 Change 是三阶段计划的**第 1 阶段**，既要交付生产可用的 Spring AI 2.1 `ChatClient` `HarnessAdapter`，也要为第 2 阶段（`durable-saa-graph`）和第 3 阶段（`durable-saa-reactagent`）建立稳定的模块骨架、依赖隔离机制、公共桥接包以及离线故障恢复测试基座。

### 关键仓库现状与约束（已核实）
1. **Durable SPI 与运行时约束**：
   - `agentscope-durable/durable-runtime` 完全不依赖 `agentscope-core`/`agentscope-harness` 或 Spring；唯一装配与业务入口为 `DurableRuntime`。
   - `HarnessAdapter`（`io.agentscope.durable.HarnessAdapter`）提供 4 个核心方法：`capabilities()`、`supportsDelegationPolicy()`、`execute(HarnessContext)`、`settle(HarnessContext, TurnStatus, String)`。
   - `TransactionalSessionBackend.commit(...)` 强制以下事务不变量（实现时必须逐条满足）：
     - `Commit.checkpoint` 是对后端不透明的 `JsonNode`，但一旦 Thread 存在非空 checkpoint，后续提交**不能传 `null`**（`Cannot discard native state`）；`Commit.journal` 可为 `null`（参见 `RemoteSubagentAdapter`）。
     - `Commit.status == SUCCEEDED` 时，若存在未消费的 `input:steer` / `input:inject`（`r.pendingInputs` 非空），后端抛出 `CONFLICT: Accepted input must be applied before task completion`。
     - `r.status == PAUSING` 时，提交终态会抛出 `CONFLICT: Pause must be acknowledged`；适配器必须提交 `TurnStatus.PAUSED` 确认暂停。
     - `Commit.status.terminal()` 时不允许存在未结清的外部工具（`pendingToolResults != 0`）；`SUCCEEDED` 时不允许存在未应用的工具结果（`unappliedToolResults != 0`）；应用工具结果（`appliedResults` 非空）时 `checkpoint` 必须非空。
     - `Commit.status == WAITING` 时，必须提供非空 `WaitCondition`，或存在 `unappliedToolResults > 0`（等待外部 Hands 工具）。
     - 取消请求生效后（`r.cancel == true`），除 `TurnStatus.CANCELLED` 结算外，普通 `RUNNING`/`SUCCEEDED` 提交会被 `FENCED` 拒绝。
   - `EventProjection` 与 `protocol/schema.json` 要求：
     - 公开消息事件 `message.completed` 必须包含 `messageId`、`attempt`、`revision`、`text`、`message`（`DurableMessages.Message` 结构，`schemaVersion="1"`）；
     - 实时预览通过 `HarnessContext.publish(List<LiveEventInput>)` 发送 `message.started`、`message.delta`、`thinking.delta`、`tool.arguments.delta`（只能在对应 Run/Step 上下文确立后发送，尽力而为，不携带游标）；
     - 工具生命周期事件：Hands 工具由后端自动发射 `tool.requested` / `tool.dispatching` / `tool.progress` / `tool.result.accepted` / `tool.result.applied`；本地工具与确认等待由适配器发射 `tool.call.updated`（字段见 `AgentScopeToolEvents` 与 `EventProjection.applyTool`）；
     - 人工审批交互通过 `interaction.requested` / `interaction.resolved`（`id`、`kind="confirmation"`、`status`、`call`、`automatic=false`）配对 `WaitCondition("interaction:" + id, 0)`，与 `turn.pendingInteractions()` 和 `turn.respond(reqId, id, boolean)` 对接。
2. **依赖与版本约束（已核实）**：
   - 仓库根 `agentscope-dependencies-bom/pom.xml` 当前仅对 Spring 锁定了 3 个坐标：`spring-webflux:7.0.7`、`spring-context:7.0.7`、`spring-boot-autoconfigure:4.0.4`，并未导入全局 `spring-boot-dependencies`；Jackson 2 锁定为 `2.21.1`。
   - `agentscope-durable/pom.xml` 已通过 `<maven.deploy.skip>true</maven.deploy.skip>` 标记为开发态，并局部管理了 `java-json-canonicalization.version`。
   - Spring AI `2.1.0` 对齐 Spring Boot `4.2.0` / Spring Framework `7.1.x` 并全面迁移至 **Jackson 3（`tools.jackson.*`）**；`Message` 体系升级为有序 `MessagePart`（`org.springframework.ai.chat.messages.part`：`TextPart`、`ReasoningPart`、`ToolCallPart`、`ToolResultPart`、`MediaPart`、`UnknownPart`）；工具循环默认由 `ChatClient` 的 `ToolCallingAdvisor` + `ToolCallingManager` 驱动；旧 `ChatMemory` 之外新增了 `org.springframework.ai.session.advisor.SessionMemoryAdvisor` / `SessionTurnAdvisor`。
   - Java 17 目标编译版本，禁用 preview 特性与 switch pattern matching，强制 Spotless（Google Java Format AOSP）与 Apache 2.0 License 头。

## Goals / Non-Goals

**Goals:**
- 在单模块 `agentscope-durable/durable-adapters/durable-adapter-harness-saa` 中建立清晰的包边界，为 Change 1/2/3 提供可扩展、无循环依赖、类加载严格隔离的架构。
- 让 Spring AI `ChatClient` 在不放弃用户自定义 Advisor（如 RAG、日志、安全护栏）的前提下，获得 `RecoveryBoundary.TOOL_BOUNDARY`、`EventDelivery.DELTA`、`externalTools = true`（Hands/Sandbox/MCP）、HITL 审批、本地工具真实恢复与 Backend-only `restore`/`fork`。
- 彻底隔离 Jackson 3（Spring AI 侧）与 Jackson 2（Durable Runtime 侧），防止序列化丢字段（尤其是 `MessagePart` 与推理签名）或可移植数字校验失败。
- 避免将 Spring `7.0.7` 与 `7.1.x` 混入同一类路径，同时不影响仓库其他模块构建。

**Non-Goals:**
- 本 Change **不引入**任何 `com.alibaba.cloud.ai.*`（SAA Graph / ReactAgent）代码或依赖（留待 Change 2 与 Change 3）。
- 本 Change **不新增**独立的 Spring Boot Auto-Configuration Starter 模块（复用既有 `durable-webmvc`/`durable-webflux` starter 与 `DurableRuntime` 组装入口）。
- 本 Change **不修改** `durable-runtime`、`durable-worker`、`agentscope-core`、`agentscope-harness` 或 `agentscope-distribution/agentscope-all/pom.xml`。
- 本 Change **不实现** Durable 队列化远程模型执行（`ModelWorker` / `ModelExecutions`）和版本化文件工作区（`DurableWorkspaceStore`），后续按需独立演进。

## Decisions

### Decision 1: 单模块包布局与依赖隔离策略
- **选择**：
  - 模块路径：`agentscope-durable/durable-adapters/durable-adapter-harness-saa`，`artifactId = agentscope-durable-adapter-harness-saa`。
  - 包结构（为 Change 1/2/3 预先定界）：
    - `io.agentscope.durable.saa.common`（Change 1 建立，Change 2/3 复用）：零 `com.alibaba.cloud.ai.*` 引用。
    - `io.agentscope.durable.saa.chatclient`（Change 1 建立）：零 `com.alibaba.cloud.ai.*` 引用。
    - `io.agentscope.durable.saa.graph`（预留给 Change 2）：可依赖 `common` 与 `spring-ai-alibaba-graph-core`。
    - `io.agentscope.durable.saa.reactagent`（预留给 Change 3）：可依赖 `common`、`graph` 与 `spring-ai-alibaba-agent-framework`。
  - POM 依赖管理：
    - 在 `agentscope-durable/pom.xml` 的 `<properties>` 定义 `<spring-ai.version>2.1.0</spring-ai.version>`、`<spring-ai-alibaba.version>2.1.0.1</spring-ai-alibaba.version>`、`<spring-boot-saa.version>4.2.0</spring-boot-saa.version>`。
    - 在 `durable-adapter-harness-saa/pom.xml` 的 `<dependencyManagement>` 中依次导入：
      1. `org.springframework.boot:spring-boot-dependencies:${spring-boot-saa.version}`
      2. `org.springframework.ai:spring-ai-bom:${spring-ai.version}`
      （Change 2/3 再追加 `com.alibaba.cloud.ai:spring-ai-alibaba-bom:${spring-ai-alibaba.version}`）。
    - 因为 Maven 优先采用子模块自身 `<dependencyManagement>`，该模块内所有 `org.springframework:*` 将统一对齐 Spring Boot `4.2.0` 对应的 Spring Framework `7.1.x`，覆盖掉根 `agentscope-dependencies-bom` 里的 `spring-context:7.0.7` / `spring-webflux:7.0.7`，而其他模块完全不受影响。
    - 模块测试依赖仅引入 `agentscope-durable-runtime`（含 `test-jar`）、`agentscope-extensions-durable-jdbc`（含 `test-jar`）、`agentscope-extensions-durable-sandbox`、`agentscope-durable-worker`，**不引入**基于 Boot 4.0.3 的 `agentscope-durable-webmvc/webflux-spring-boot-starter`。
- **备选方案及放弃原因**：
  - *方案 B（直接升级全仓根 BOM 的 Spring Boot 到 4.2.0）*：会波及全部 15 个 `agentscope-spring-boot-starters` 和已有示例，爆炸半径过大；仅当实测模块级局部 BOM 无法解决编译/测试冲突时才作为回退选项。
  - *方案 C（不导入 `spring-boot-dependencies:4.2.0`，只导入 `spring-ai-bom:2.1.0`）*：根 BOM 里的 `spring-context:7.0.7` 会覆盖传递依赖中的 `7.1.x`，导致 `spring-core:7.1.x` 与 `spring-context:7.0.7` 混用风险。

### Decision 2: Jackson 3 ↔ Jackson 2 无损桥接与消息序列化分层
- **选择**：在 `io.agentscope.durable.saa.common` 中实现 `DurableJacksonBridge`：
  - 内部持有一个不可变的 Jackson 3 `tools.jackson.databind.json.JsonMapper`（配置 Spring AI 消息/多态模块，如实测 Spring AI 2.1 提供官方 Jackson 3 `ObjectMapper`/`JsonMapper` 工厂则直接复用）。
  - 提供双向转换方法：
    - `toJackson2(Object jackson3Pojo)` / `toJackson2(tools.jackson.databind.JsonNode)`：通过 UTF-8 JSON 字符串桥接至 `DurableJson.parse(...)`（返回 `com.fasterxml.jackson.databind.JsonNode`），并校验 `DurableJson.requirePortableNumbers(...)`。
    - `fromJackson2(com.fasterxml.jackson.databind.JsonNode, Class<T> / JavaType)`：通过 `DurableJson.json(node)` 桥接回 Jackson 3 反序列化。
  - **私有状态 vs 公开投影分离**：
    - 私有 `checkpoint` 中的每条 Spring AI `Message` 完整保留消息类型（`USER`/`ASSISTANT`/`SYSTEM`/`TOOL`）、有序 `MessagePart`（`TextPart`、`ReasoningPart`、`ToolCallPart`、`ToolResultPart`、`MediaPart`、`UnknownPart` 含 `OpaquePayload`）、`ToolCall` 列表、`ToolResponse` 列表与 `metadata`（使用显式带 `kind` 字段的信封结构，确保 Java 17 跨 JVM 进程重启后 100% 可逆反序列化）。
    - 公开 `DurableMessages.Message` 仅投影协议允许的 `Text`/`Image`/`Audio`/`Video`（以及按 `ThinkingPolicy` 开关决定的 `thinking` 文本列表），绝不将原始 Spring AI 对象或私有推理签名泄露到公开事件或 `history()`。
- **备选方案及放弃原因**：
  - *仅序列化 `message.getText()` 与 `toolCalls`*：在 Spring AI 2.1 中会丢失 `ReasoningPart` 的 `OpaquePayload`（如 Gemini/Anthropic thought signature），导致带工具调用的多轮恢复被模型提供商拒绝。

### Decision 3: `ChatClient` 执行循环如何做到 `TOOL_BOUNDARY` + 保留用户自定义 Advisors
- **选择**：采用 **Durable 托管的 `ToolCallingManager` + 可控中断信号（`DurableYieldException`）** 驱动 `ChatClient` 推理与工具循环，同时保留用户配置在 `ChatClient.Builder` 上的所有非冲突 Advisors：
  1. **冲突检测（Fail-Fast）**：
     - 构造 `ChatClient` 前通过 `ChatClientBuilderInspector`（或通过自定义 `Advisor` 包装/检查 `ChatClient.Builder` 已注册的 `defaultAdvisors`）检测并拒绝外部持久化 Memory/Session Advisors：包括实现 `BaseChatMemoryAdvisor` 的类（如 `MessageChatMemoryAdvisor`、`PromptChatMemoryAdvisor`、`VectorStoreChatMemoryAdvisor` 若与会话记忆冲突）以及 `org.springframework.ai.session.advisor.*`（`SessionMemoryAdvisor`、`SessionTurnAdvisor`）。实测时需核对 Spring AI `2.1.0` 中 `DefaultChatClientBuilder` 的可读字段/方法，必要时通过 `ChatClient.Builder` 包装或外层 `CallAdvisor`/`StreamAdvisor` 拦截校验顾问链（`AdvisorChain`）中的所有顾问类型，确保任何绕过也能在调用 LLM 前 100% 被拦截并抛出 `DurableException(Code.INVALID)`！
  2. **接管工具循环**：
     - 适配器通过 `ToolCallingAdvisor.builder().toolCallingManager(durableToolCallingManager)...`（或安装优先级高于默认 `ToolCallingAdvisor` 的 `DurableToolCallingAdvisor`，并强制 `ToolCallingChatOptions.internalToolExecutionEnabled(false)` 防止底层 `ChatModel` 悄悄自行执行工具）接管每一轮工具调用。
     - **流式分片与单步边界**：
       - 在流式 `ChatClient.prompt()...stream().chatResponse()` 中，适配器挂载一个 `DurableStreamObserverAdvisor`（或外层流消费），在收到每个 `ChatResponse` chunk 时聚合增量文本、`ReasoningPart` 与 `ToolCall` 参数增量，并立即通过 `context.publish(...)` 发送 `LiveEventInput`（`message.started`、`message.delta`、`thinking.delta`、`tool.arguments.delta`）。
       - 当一次 LLM 生成结束且响应包含 `toolCalls` 时，`DurableToolCallingManager.executeToolCalls(prompt, chatResponse)` 被触发：
         - **步骤 A（模型结果落盘）**：先执行 `context.check()` 校验租约，将本次生成的 `AssistantMessage` 写入 `ChatClientCheckpoint.messages`，初始化 `turnState.pendingToolCalls`，连同 `message.completed`、`StepChange(REASONING, COMPLETED)` 与外部分发 `Commit.tools`（针对路由到 Hands 的工具）**原子提交**到 `HarnessContext.commit(...)`。
         - **步骤 B（按工具类别分流）**：
           - **存在未完成的 Hands 外部工具**：提交 `TurnStatus.WAITING`（`waiting = null`，后端依据 `pendingToolResults > 0` 挂起）并抛出内部受控异常 `DurableYieldException` 退出流，释放租约，等待 Hands 完成。
           - **存在需人工确认（HITL）的工具**（来自 Spring AI `@Tool(requiresConfirmation = true)` 元数据或适配器配置的 `Predicate<ToolCall>`）：提交 `interaction.requested`（`kind="confirmation"`）+ `TurnStatus.WAITING` + `WaitCondition("interaction:" + id, 0)`，抛出 `DurableYieldException` 退出。
           - **本地进程内工具**：按冻结的 `LocalToolRecovery.Replay`（`SAFE` / `NEVER`，默认 `NEVER`）逐个执行：执行前先原子提交 `tool.call.updated(RUNNING)` + `pendingToolCalls[callId].dispatched = true`；执行后将结果写入 `pendingToolCalls[callId].result` 并提交 `tool.call.updated(SUCCEEDED/FAILED, applied=true)`；全部本地工具结束后将 `ToolResponseMessage` 写入 `checkpoint.messages`、清空 `pendingToolCalls`，检查 `draining`/`PAUSING`/`cancel`/`pendingInputs`（`steer`/`inject`），若需暂停或让出则提交 `PAUSED`/`RUNNING` 后抛出 `DurableYieldException`，否则返回 `ToolExecutionResult` 让 `ToolCallingAdvisor` 继续下一轮推理（或外层循环发起下一次单步调用）。
     - **恢复路径（`execute(context)` 入口）**：
       1. 读取 `frame = context.initialFrame()`，反序列化 `ChatClientCheckpoint`（空则初始化为空历史）。
       2. 检查 `draining()` 与 `PAUSING`（若正在暂停则确认 `PAUSED` 返回）。
       3. **恢复未决工具状态（无需先调 LLM）**：
          - 若 `turnState` 属于当前 `turnId` 且存在 `pendingToolCalls`：
            - 对 `EXTERNAL_HANDS` 工具：从 `frame.tools()` 匹配 `callId`；若仍有非终态工具则返回等待；若全部终态则转换为 `ToolResponseMessage`，记录 `AppliedResult(executionId, RunStepRef)`，原子提交新 checkpoint（将 `ToolResponseMessage` 写入历史并清空对应 `pendingToolCalls`）。
            - 对 `APPROVAL_REQUIRED` 工具：从 `frame.signals()` 查找 `interaction:<id>`；若尚未到达则继续等待；若已到达则校验布尔值、消费信号、发射 `interaction.resolved`：批准则转入 Hands 或本地执行，拒绝则写入拒绝 `ToolResponseMessage`。
            - 对 `LOCAL` 已 `dispatched=true` 但无结果的崩溃中断工具：若 `frame.signals()` 包含 `WaitCondition.NATIVE_TOOL_RECONCILIATION` 对账信号则应用已核实结果并消费信号；否则按冻结策略：`SAFE` 直接按冻结参数重放，`NEVER` 发射 `tool.call.updated(UNKNOWN)` 并提交 `TurnStatus.WAITING` + `WaitCondition(NATIVE_TOOL_RECONCILIATION, 0)` 后返回！
       4. **消费首次输入与 `steer`/`inject` 信号**：
          - 若 `frame.turn().inputMessageId()` 尚未应用于当前 `turnId`，转换 `frame.input()` 为 `UserMessage` 加入历史；
          - 检查 `context.pendingInputs()` 中未消费的 `input:steer` / `input:inject` 信号，转换为 `UserMessage` 加入历史并在下一次提交中标记 `consumedSignals`。
       5. 调用 `context.prepareRun()` 获取稳定 `runId`，启动 `ChatClient` 执行；完成后再次检查 `context.pendingInputs()`（防止完成瞬间竞态到达新 `steer`/`inject` 导致后端报 `CONFLICT`），若有新输入则继续循环；若已无待处理输入，清空 `turnState`，提交 `TurnStatus.SUCCEEDED`、`RunChange(COMPLETED)`、`output`（最终公开 `DurableMessages.Message` JSON）与最终 `checkpoint`。
- **备选方案及放弃原因**：
  - *方案 B（完全绕开 `ChatClient`，直接循环调用 `ChatModel.stream(...)`）*：会丢失用户注册在 `ChatClient.Builder` 上的所有 `CallAdvisor` / `StreamAdvisor`（RAG、日志、护栏、模板），违背“无缝适配 Spring AI `ChatClient`”的需求目标。
  - *方案 C（放任 `ToolCallingAdvisor` 黑盒跑完整个多轮循环，仅在 Turn 结束时提交一次 checkpoint）*：只能声明 `RecoveryBoundary.CHECKPOINT` 且无法支持 `externalTools = true`（Hands 20 分钟长工具）与工具审批挂起，无法体现 Durable 核心价值。

### Decision 4: `ChatClientCheckpoint` 数据结构与 `NativeCheckpointCodec`（`restore`/`fork`）
- **选择**：
  - `ChatClientCheckpoint` JSON schema（`stateVersion = "spring-ai-chatclient-v1"`）：
    ```json
    {
      "format": "spring-ai-chatclient-v1",
      "sessionId": "...",
      "threadId": "...",
      "namespace": "...",
      "messages": [
        {
          "kind": "USER|ASSISTANT|SYSTEM|TOOL",
          "durableMessageId": "optional",
          "payload": { "...Spring AI Jackson 3 serialized message with MessageParts & metadata..." }
        }
      ],
      "turnState": null
    }
    ```
    - 当 Turn 正在执行或等待时，`turnState` 记录 `turnId`、`iteration`、`appliedInputMessageId`、`appliedSignalIds`、`pendingToolCalls`、`messageVersions`。
    - 当 Turn 到达终态（`SUCCEEDED` 或通过 `settle` 结算为 `FAILED`/`CANCELLED`）时，`turnState` 置为 `null`（表示已结清）。
  - `ChatClientCheckpointCodec` 实现 `NativeCheckpointCodec`（`harnessType() = "spring-ai-chatclient"`）；`ChatClientCheckpoints` 实现 `BiFunction<SessionBackend, CheckpointRestore, CommitReceipt>`：
    - 读取 `backend.checkpoint(source, position)`，校验 `snapshot.settled()`、`metadata.verify(...)`、`stateVersion` 匹配以及 `checkpoint.turnState == null`（否则抛出 `DurableException(Code.CONFLICT)`）；
    - 深拷贝 `checkpoint`，将 `sessionId`/`threadId`/`namespace` 重绑定为目标 `ThreadSpec`，调用 `backend.restore(new Restoration(requestId, expectedPosition, target, reboundCheckpoint, List.of(), resources, createSession))` 完成原子恢复/分叉，全过程不构造 `ChatClient` 或 `ChatModel`。

### Decision 5: `ChatClientBinding` 与外部工具 Schema 注册契约
- **选择**：
  - 定义不可变 record `ChatClientBinding(ThreadSpec definition, SessionKey session, ThreadKey thread, String turnId, String runId)` 传给用户工厂。
  - 适配器提供构建器 `SpringAiChatClientAdapter.builder(factory)`：
    - `.executors(Map<String, String>)` / `.toolBindings(Collection<ToolBinding>)`：配置路由到 Durable Hands 的工具；若通过 `ToolBinding` 提供冻结 schema，适配器将其转换为 Spring AI `ToolCallback`（仅承载 `ToolDefinition`，执行逻辑由 `DurableToolCallingManager` 拦截，绝不在本地直接执行）自动注册到 `ChatClient`；若仅通过 `Map<String, String>` 路由，则校验对应工具已在 `ChatClient.Builder` 注册，否则抛出 `DurableException(Code.INCOMPATIBLE)`。
    - `.localToolRecovery(Map<String, LocalToolRecovery.Replay>)`：配置本地工具的 `SAFE`/`NEVER` 策略（默认 `NEVER`）。
    - `.confirmationRequired(Predicate<ToolCall>)`：在 Spring AI `@Tool(requiresConfirmation = true)` 之外支持按名称/规则声明审批。
    - `.thinkingPolicy(ThinkingPolicy)`：独立控制实时 `thinking.delta` 预览与公开消息持久化 `thinking` 块（默认双关，与 `AgentScopeAdapter.ThinkingPolicy` 一致）。

### Decision 6: 示例与文档落位
- **示例**：新增 `agentscope-examples/durable/integrated/spring-ai-chatclient/`（纳入 `agentscope-examples/durable/integrated/pom.xml`），在自身 POM 中覆盖 `<spring.boot.version>4.2.0</spring.boot.version>` 以对齐 Spring AI `2.1.0`，使用离线确定性 Fake `ChatModel` + 本地 SQLite `LocalBackend` + `DirectSandboxExecutor`，通过 `run.sh` 连续启动两个 JVM 进程验证断线重启续跑与工具单次生效（零 API Key）。
- **文档**：新增中英文页面 `docs/dev/zh/docs/durable/adapters/spring-ai.md` 与 `docs/dev/en/docs/durable/adapters/spring-ai.md`（在 `docs/docs.json` 的 `dev` 导航中双语挂载），并在 `docs/dev/{zh,en}/docs/durable/index.md` 与 `agentscope-durable/README.md` 补充入口链接；Change 2 和 Change 3 将继续在同一组 Spring AI / SAA 文档页扩展 Graph 与 ReactAgent 章节。

## Risks / Trade-offs

- **[Risk] Spring AI 2.1.0 实际类签名与预研快照存在细微差异**（例如 `DefaultChatClientBuilder` 内部是否暴露已注册 Advisor 列表、`ToolCallingAdvisor` 的默认顺序与覆盖方式、`MessagePart` 的 Jackson 3 注解细节）→ **Mitigation**：`tasks.md` 第 1 步要求执行模型先配置模块 POM 并通过 `mvn dependency:tree` 与 `javap` 核对实际下载的 `spring-ai-client-chat:2.1.0` / `spring-ai-model:2.1.0` 字节码签名后再编码，禁止盲猜 API。
- **[Risk] `agentscope-dependencies-bom` 中的 `spring-context:7.0.7` / `spring-webflux:7.0.7` 污染新模块类路径** → **Mitigation**：在 `durable-adapter-harness-saa/pom.xml` 中优先声明 `spring-boot-dependencies:4.2.0` + `spring-ai-bom:2.1.0`，并把 `dependency:tree` 校验作为 Task 1 硬门禁；若实测仍发现局部隔离不可行，则停下来向用户报告并触发升级评估。
- **[Risk] 用户在 `ChatClient` 外层挂载的 `StreamAdvisor` 在收到 `DurableYieldException`（用于挂起 Hands / HITL / PAUSE）时将其包装或吞掉** → **Mitigation**：`DurableYieldException` 继承 `RuntimeException` 并在最外层调用处沿 `getCause()` 链拆包识别（同时避免被重试/兜底 Advisor 吞掉，在 `DurableToolCallingAdvisor` 设置最高外层拦截顺序捕获并返回空终止流），并在单测中覆盖“带自定义 Advisor 的挂起与恢复”场景。
- **[Risk] 流式增量聚合与 `ToolCallingAdvisor` 递归调用导致 `messageId` 碰撞或文本重复拼接** → **Mitigation**：按 `(turnId, iteration)` 确定性派生 `messageId`，每次重入模型调用递增 `attempt`，每次重放推进 `revision`，并在单测中校验 `EventProjection` 与 `DurableAguiEventAdapter` / `ClaudeEventAdapter` 对输出流的投影一致性。
- **[Risk] `agentscope-durable/scripts/verify-independent.py` 独立构建检查** → **Mitigation**：`verify-independent.py` 会从 `~/.m2/repository` 复制第三方依赖到临时仓库执行 `agentscope-durable/pom.xml -Pdurable-standalone clean install`；新模块引入纯第三方 Spring AI 依赖且不依赖任何 Managed Agents，Task 验收阶段需确保该构建通过。
