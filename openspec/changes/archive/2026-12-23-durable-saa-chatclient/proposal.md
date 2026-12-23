# Proposal

## Why

Spring AI（`2.1.0`）与 Spring AI Alibaba（SAA `2.1.0.1`）用户需要将其现有的 Agent 开发形态直接接入 AgentScope Durable，以获得任务持久化受理、断线重连、跨主机故障接管、人工审批挂起、Brain–Hands 工具分离与历史分支（`restore`/`fork`）能力，同时保持 Durable 自身的公共 API、HTTP/SSE 协议和部署架构不变。

为了支撑三个目标形态（Spring AI `ChatClient`、SAA `StateGraph/CompiledGraph`、SAA `ReactAgent`）按技术栈分层由不同执行者稳定接力落地，整个接入计划拆分为 3 个严格串行的 OpenSpec Change，均落在同一个新增适配模块 `agentscope-durable/durable-adapters/durable-adapter-harness-saa` 中：
1. **`durable-saa-chatclient`（本 Change，第 1 阶段）**：搭建 `agentscope-durable-adapter-harness-saa` 模块基座、Spring AI `2.1.0` / Boot `4.2.0` 局部隔离依赖管理、Spring AI 公共桥接层，并交付完整的 `ChatClient` `HarnessAdapter` 实现。
2. **`durable-saa-graph`（第 2 阶段，依赖本 Change）**：复用本 Change 的模块与公共层，引入 `<optional>true</optional>` 的 `spring-ai-alibaba-graph-core:2.1.0.1`，实现 `StateGraph`/`CompiledGraph` 适配。
3. **`durable-saa-reactagent`（第 3 阶段，依赖第 2 阶段）**：复用前两阶段的公共层与 Graph 检查点/中断内核，引入 `<optional>true</optional>` 的 `spring-ai-alibaba-agent-framework:2.1.0.1`，实现 `ReactAgent` 适配。

本 Change 解决的核心问题是：在不污染 `durable-runtime` 框架中立性、不破坏主仓库现有 Spring Boot `4.0.4` / Spring `7.0.7` 构建的前提下，建立 Spring AI 2.1 与 Durable SPI 之间的完整契约桥梁，并让纯 Spring AI `ChatClient` 用户无需引入 SAA 依赖即可获得具备 `TOOL_BOUNDARY` 恢复边界与 Brain–Hands 分离能力的持久化执行引擎。

## What Changes

- **新增 Maven 适配模块与依赖治理**：
  - 在 `agentscope-durable/durable-adapters/durable-adapter-harness-saa` 下新增 `io.agentscope:agentscope-durable-adapter-harness-saa`，注册到 `agentscope-durable/durable-adapters/pom.xml`。
  - 在 `agentscope-durable/pom.xml` 中新增局部版本属性（`spring-ai.version=2.1.0`、`spring-ai-alibaba.version=2.1.0.1`、`spring-boot-saa.version=4.2.0`），并在 `durable-adapter-harness-saa/pom.xml` 的 `<dependencyManagement>` 中局部导入 `spring-boot-dependencies:4.2.0` 与 `spring-ai-bom:2.1.0`，在不改动根 `agentscope-dependencies-bom/pom.xml`（Spring `7.0.7` / Boot `4.0.4`）的前提下确保本模块内 Spring Framework `7.1.x` 版本统一。
  - 将 `agentscope-durable-adapter-harness-saa` 加入 `agentscope-distribution/agentscope-bom/pom.xml` 进行版本管理；**不加入** `agentscope-distribution/agentscope-all/pom.xml` 的 uber-jar。
- **构建 Spring AI 公共桥接层（`io.agentscope.durable.saa.common`）**：
  - **Jackson 3 ↔ Jackson 2 桥接（`DurableJacksonBridge`）**：Spring AI 2.1 / Boot 4.2 使用 Jackson 3（`tools.jackson.*`），`durable-runtime` 使用 Jackson 2（`com.fasterxml.jackson.*`）；提供无损字符串/树桥接工具及可移植数字校验，避免跨包类型混用。
  - **消息与多模态编解码（`SpringAiMessages`）**：双向转换 `DurableMessages.Input`（`text`/`image`/`audio`/`video` + `url`/`base64`）与 Spring AI 2.1 `UserMessage`/`Media`/`MessagePart`；将 `AssistantMessage`（含 `TextPart`/`ReasoningPart`/`MediaPart`）投影为符合 `protocol/schema.json` 的公开 `DurableMessages.Message`；私有检查点通过 Jackson 3 完整保留有序 `MessagePart` 与 `OpaquePayload`（例如 Gemini/Anthropic 推理签名）。
  - **工具结果与错误分类（`SpringAiToolResults`、`SpringAiErrorClassifier`）**：将 Durable Hands 返回的 `ExecutionResult`（含 `mcp.result.v1`、`durable.batch.v1`、纯文本/JSON、错误/取消/拒绝状态）转换为 Spring AI `ToolResponseMessage.ToolResponse`；将 Spring AI 模型/传输异常分类为可重试（`UNAVAILABLE`）与不可重试（`INVALID`）。
  - **公开事件与实时预览映射（`SpringAiMessageEvents`、`SpringAiToolEvents`）**：严格遵循 `EventProjection` 与 `protocol/schema.json` 契约，维护跨 Run 稳定的逻辑 `messageId`、`attempt`、`revision`，发射 `message.started`/`message.delta`/`thinking.delta`/`tool.arguments.delta`（`LiveEvent`）以及 `message.completed`/`tool.call.updated`/`interaction.requested`/`interaction.resolved`（`PublicEvent`）。
  - **工具路由与恢复策略（`DurableToolRouter`、`LocalToolRecovery`）**：统一处理 `ToolBinding` / `Map<String, String>` Hands 路由、工具审批（HITL `confirmation`）以及本地工具的 `SAFE`/`NEVER`/`UNKNOWN` 真实恢复策略。
- **实现 Spring AI `ChatClient` 适配器（`io.agentscope.durable.saa.chatclient`）**：
  - 提供 `SpringAiChatClientAdapter`（实现 `HarnessAdapter`），声明 `stateVersion="spring-ai-chatclient-v1"`、`RecoveryBoundary.TOOL_BOUNDARY`、`EventDelivery.DELTA`、`externalTools=true`、`inputContentTypes=["text","image","audio","video"]`。
  - 采用**严格 Factory-of-Builder 契约**（`Function<ChatClientBinding, ChatClient.Builder>`），每次调用由 Durable 注入调用级状态与工具循环控制；检测到冲突的外部持久化 Advisor（如 `ChatMemoryAdvisor`/`MessageChatMemoryAdvisor`/`PromptChatMemoryAdvisor`/`SessionMemoryAdvisor`/`SessionTurnAdvisor`）时 **fail-fast** 抛出 `DurableException(Code.INVALID)`。
  - 支持流式输出预览、工具调用前原子提交检查点、Hands 外部工具挂起与恢复应用、审批确认（`requiresConfirmation` 或审批规则）、本地工具 `SAFE`/`NEVER`/`UNKNOWN` 恢复与对账、全部 Turn 控制（`steer`/`inject`/`withdraw`/`pause`/`resume`/`cancel`、`draining` 让出）及 `settle(FAILED/CANCELLED)` 清理未结清状态。
  - 实现 `ChatClientCheckpointCodec`（实现 `NativeCheckpointCodec`）与 `ChatClientCheckpoints`，接入 `DurableRuntime.Builder.checkpoints(...)`，支持不启动 `ChatClient`/LLM 的 `thread.restore()`、`thread.fork()`、`thread.forkSession()`。
- **离线验证、示例与文档**：
  - 完整离线单测、故障注入测试、双 JVM 进程重启恢复测试（基于 SQLite + `DirectSandboxExecutor`，零 API Key）以及纯 Spring AI 类加载隔离测试（不依赖 `com.alibaba.cloud.ai.*`）。
  - 在 `agentscope-examples/durable/integrated/` 下新增离线可运行的 Spring AI `ChatClient` Durable 示例（演示双 JVM 启动与重启续跑）。
  - 同步更新 `docs/dev/zh/docs/durable/` 与 `docs/dev/en/docs/durable/` 文档（及 `docs/docs.json` 的 `dev` 导航）。

## Capabilities

### New Capabilities

- `durable-spring-ai-bridge`: Spring AI 2.1 与 AgentScope Durable 之间的共享桥接基础设施（模块与依赖隔离、Jackson 3/2 桥接、消息/多模态/MessagePart 编解码、Hands 工具结果转换、公共与实时事件投影、错误分类及类加载隔离契约）。
- `durable-chatclient-harness`: 基于 Spring AI 2.1 `ChatClient` 的 Durable `HarnessAdapter` 能力（严格 Factory-of-Builder 接入、外部 Memory/Session Advisor 冲突拦截、`TOOL_BOUNDARY` 检查点与恢复、Hands 外部工具与本地工具真实恢复、HITL 审批、流式预览、Turn 运行控制与 Backend-only `restore`/`fork`）。

### Modified Capabilities

<!-- 无现有 main spec 变更 -->

## Impact

- **代码影响范围**：
  - 新增模块：`agentscope-durable/durable-adapters/durable-adapter-harness-saa/`
  - 修改 POM：`agentscope-durable/pom.xml`、`agentscope-durable/durable-adapters/pom.xml`、`agentscope-distribution/agentscope-bom/pom.xml`、`agentscope-examples/durable/integrated/pom.xml`
  - 新增示例：`agentscope-examples/durable/integrated/spring-ai-chatclient/`
  - 新增/更新文档：`docs/dev/zh/docs/durable/`、`docs/dev/en/docs/durable/`、`docs/docs.json`（仅 `dev` 节）
  - **不改动**：`agentscope-durable/durable-runtime`、`agentscope-durable/durable-worker`、`agentscope-core`、`agentscope-harness`、`agentscope-dependencies-bom/pom.xml`（除非实测证明 Spring `7.1.x` 无法在模块内局部隔离）、`agentscope-distribution/agentscope-all/pom.xml`。
- **依赖影响**：
  - 主编译依赖新增 `org.springframework.ai:spring-ai-client-chat:2.1.0` 与 `org.springframework.ai:spring-ai-model:2.1.0`（通过局部 BOM 管理）；本模块测试不依赖主仓库的 Spring Boot `4.0.3` starters。
  - 后续 Change 2/3 将在同一模块内追加 `<optional>true</optional>` 的 SAA 依赖；本 Change 建立的 `common` 与 `chatclient` 包不得引入任何 `com.alibaba.cloud.ai.*` 依赖。
- **硬约束遵循**：
  - 零 Managed Agents 依赖；不引入新的 Client 门面（唯一入口为 `DurableRuntime`）；不设计向后兼容/旧格式降级路径；严格遵守 Java 17（无 preview 特性、无 switch pattern matching）、Spotless 格式、Apache 2.0 License 头。
