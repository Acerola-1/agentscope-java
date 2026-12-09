# Proposal

## Why

Spring AI Alibaba（SAA `2.1.0.1`）的 `ReactAgent`（位于 `spring-ai-alibaba-agent-framework`）是面向 Java 开发者的核心高阶智能体形态，构建在 SAA Graph Core 之上，提供完整的 ReAct 推理-工具循环、生命周期 Hooks（如 `SummarizationHook`、`HumanInTheLoopHook`）、`ModelInterceptor`/`ToolInterceptor` 拦截器链、声明式工具审批与工具预算控制。虽然 `ReactAgent` 底层是图结构，但仅通过通用 `StateGraph` 适配只能声明节点级 `RecoveryBoundary.CHECKPOINT`；通过专门的 `SaaReactAgentAdapter` 接入其 `ModelInterceptor`、`ToolInterceptor` 与 `HumanInTheLoopHook`，可以将 SAA `ReactAgent` 提升至完整的 **`RecoveryBoundary.TOOL_BOUNDARY` + `externalTools = true`（Brain–Hands 长工具分离）+ 逐工具真实恢复策略（`SAFE`/`NEVER`/`UNKNOWN`）+ 混合审批批处理**，达到与 `AgentScopeAdapter.forReAct(...)` 对等的生产级 Durable 恢复语义。

本 Change 是三阶段串行计划的**第 3 阶段（收官阶段）**：
- **前置依赖**：必须先完成第 1 阶段 `durable-saa-chatclient`（`agentscope-durable-adapter-harness-saa` 模块与 `io.agentscope.durable.saa.common` 公共桥接层）和第 2 阶段 `durable-saa-graph`（`io.agentscope.durable.saa.graph` 检查点保存器 `DurableGraphCheckpointSaver`、`GraphStateBridge`、`GraphInterruptionBridge` 与 `GraphCheckpointCodec`）。

## What Changes

- **模块依赖扩展（保持 SAA Agent Framework 可选与类加载隔离）**：
  - 在 `agentscope-durable/durable-adapters/durable-adapter-harness-saa/pom.xml` 中新增 `<optional>true</optional>` 依赖 `com.alibaba.cloud.ai:spring-ai-alibaba-agent-framework`（版本由 `spring-ai-alibaba-bom:2.1.0.1` 管理）。
  - 严格保持 `common` 与 `chatclient` 包零 `com.alibaba.cloud.ai.*` 引用，且 `graph` 包零 `com.alibaba.cloud.ai.graph.agent.*` 引用（仅使用 Graph Core 的用户不需引入 Agent Framework）。
- **实现 `SaaReactAgentAdapter`（`io.agentscope.durable.saa.reactagent`）**：
  - 实现 `HarnessAdapter`，声明 `stateVersion="saa-reactagent-v1"`、`RecoveryBoundary.TOOL_BOUNDARY`、`EventDelivery.DELTA`、`externalTools=true`、`inputContentTypes=["text","image","audio","video"]`。
  - 采用**严格 Factory-of-Builder 契约**（`Function<ReactAgentBinding, ReactAgent.Builder>`），支持用户保留全部非冲突的 SAA `Hooks`（如 `SummarizationHook`、`HumanInTheLoopHook`）与自定义 `ModelInterceptor`/`ToolInterceptor`；检测到用户在 `ReactAgent.Builder` 上配置了冲突的外部 `BaseCheckpointSaver` 或外部 `SessionMemoryAdvisor`/`ChatMemory` 时 **fail-fast** 抛出 `DurableException(Code.INVALID)`。
  - **复用第 2 阶段 Graph 内核**：通过 `.saver(durableSaver)` 注入基于 `DurableGraphCheckpointSaver` 扩展的 `ReactAgent` 检查点持久化层，以 `SessionBackend` 作为唯一事实源。
  - **模型边界拦截（`ReactAgentDurableModelInterceptor`）**：
    - 推理调用前校验租约、`draining()`、`PAUSING` 与 `cancellationRequested`；注入确定性幂等标识（当底层模型支持 header/metadata 时）；发射 `model.call.started` 与 `StepChange(REASONING)`；
    - 对本轮已提交 checkpoint 的模型回复支持本地重放（崩溃后不重复向 LLM 计费）；
    - 模型返回后记录 `model.call.completed`（含 `TokenUsage`）与 `message.completed`，流式阶段推送 `message.started`/`message.delta`/`thinking.delta`/`tool.arguments.delta`。
  - **工具边界拦截（`ReactAgentDurableToolInterceptor`）**：
    - **Hands 外部工具（`executors` / `ToolBinding`）**：拦截匹配工具调用，原子提交检查点与 `Commit.tools` 并挂起 Turn（`TurnStatus.WAITING`），释放租约；接管恢复后在 `Frame.tools()` 读到终态 `ExecutionResult` 时提交 `AppliedResult` 并直接返回转换后的 `ToolCallResponse`，绝不重复派发；冻结工具 schema 自动注册为 SAA/Spring AI `ToolCallback`。
    - **混合审批与 Human-in-the-Loop（`HumanInTheLoopHook` / 声明式审批）**：复用 Change 2 的 `GraphInterruptionBridge`，支持同一批次工具调用混合 **批准（APPROVED）/ 修改参数（EDITED）/ 拒绝（REJECTED）** 的跨重启恢复，并保留提供方缺失或重复 `toolCallId` 时的独立决策对应关系。
    - **本地进程内工具真实恢复**：支持逐工具配置冻结恢复策略 `Replay.SAFE` / `Replay.NEVER`（默认 `NEVER`）；派发前提交 `RUNNING` 意图，若执行中途 Brain 崩溃，`SAFE` 按冻结参数重放，`NEVER` 标记 `UNKNOWN` 并停在 `WaitCondition.NATIVE_TOOL_RECONCILIATION` 等待宿主提交核实证据后继续，绝不静默重复副作用。
  - **Turn 运行控制与终态结算**：完整支持 `steer`、`inject`、`withdraw`、`pause`/`resume`、`cancel`、`draining()` 以及 `settle(FAILED/CANCELLED)`（清理未决工具/中断运行态，保留已结清多轮对话上下文）。
- **实现 Backend-only `restore`/`fork`（`NativeCheckpointCodec`）**：
  - 实现 `ReactAgentCheckpointCodec`（复用 `GraphCheckpointCodec` 基座）与 `ReactAgentCheckpoints`，接入 `DurableRuntime.Builder.checkpoints(...)`，支持不构造 `ReactAgent`/LLM 的 `thread.restore()`、`thread.fork()`、`thread.forkSession()`。
- **离线验证、示例与文档**：
  - 离线单测、Hands 故障注入恢复测试、混合 HITL 审批恢复测试、本地工具 `SAFE`/`NEVER`/`UNKNOWN` 对账测试、双 JVM 进程重启恢复测试以及三层类加载隔离验证（纯 Spring AI / 仅 Graph / 全量 SAA）。
  - 在 `agentscope-examples/durable/integrated/saa-reactagent/` 下新增离线可运行的 SAA `ReactAgent` Durable 示例（演示 ReAct 循环 + HITL 审批 + Hands 沙箱工具 + 双 JVM 进程重启续跑，零 API Key）。
  - 补全 `docs/dev/zh/docs/durable/adapters/spring-ai.md` 与 `docs/dev/en/docs/durable/adapters/spring-ai.md` 的 SAA `ReactAgent` 章节及三形态对比选型表，更新示例目录。

## Capabilities

### New Capabilities

- `durable-saa-reactagent-harness`: 基于 Spring AI Alibaba 2.1 `ReactAgent` 的 Durable `HarnessAdapter` 能力（可选依赖隔离、严格 Factory-of-Builder 与冲突拦截、`TOOL_BOUNDARY` 恢复边界、`ModelInterceptor` 模型边界控制与防重复计费、`ToolInterceptor` 驱动的 Brain–Hands 外部工具与本地工具 `SAFE`/`NEVER`/`UNKNOWN` 真实恢复、`HumanInTheLoopHook` 混合审批批处理、Turn 控制与 Backend-only `restore`/`fork`）。

### Modified Capabilities

<!-- 无现有 main spec 变更；纯增量扩展 durable-adapter-harness-saa 模块，复用 Change 1 与 Change 2 基础设施且不破坏其契约 -->

## Impact

- **代码影响范围**：
  - 扩展模块：`agentscope-durable/durable-adapters/durable-adapter-harness-saa/`（`pom.xml` 新增 `<optional>true</optional>` SAA Agent Framework 依赖；新增 `io.agentscope.durable.saa.reactagent.*` 包及测试）
  - 新增示例：`agentscope-examples/durable/integrated/saa-reactagent/`（注册到 `agentscope-examples/durable/integrated/pom.xml`）
  - 更新文档：`docs/dev/zh/docs/durable/adapters/spring-ai.md`、`docs/dev/en/docs/durable/adapters/spring-ai.md`、`docs/dev/{zh,en}/docs/durable/examples/catalog.md`、`agentscope-durable/README.md`
  - **不改动**：`durable-runtime`、`durable-worker`、`agentscope-core`、`agentscope-harness`、`agentscope-dependencies-bom`、`agentscope-distribution/agentscope-all`、`chatclient` 与 `graph` 已有公开 API。
- **依赖影响**：
  - 在 `durable-adapter-harness-saa/pom.xml` 新增 `<optional>true</optional>` 依赖 `com.alibaba.cloud.ai:spring-ai-alibaba-agent-framework`；纯 Spring AI 用户与纯 Graph 用户均不受类加载影响。
- **硬约束遵循**：
  - 零 Managed Agents 依赖；不引入新 Client 门面；不做向后兼容/旧格式降级；Java 17 无 preview 特性；保留 Apache 2.0 License 头与 Spotless 格式。
