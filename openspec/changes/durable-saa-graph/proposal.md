# Proposal

## Why

Spring AI Alibaba（SAA `2.1.0.1`）的核心编排引擎是 Graph Core（`StateGraph` / `CompiledGraph` / `OverAllState`），支持多节点条件路由、并行分支、人工审批中断（`InterruptionMetadata`）和图检查点（`BaseCheckpointSaver`）。用户希望将基于 SAA Graph 构建的复杂工作流与多智能体编排直接接入 AgentScope Durable，在不改变 Durable 公共 API/协议/部署架构的前提下，获得 Durable 的租约 Fencing、原子提交、断线重连、任务排队/控制、跨主机自动接管与历史分叉能力，同时为第 3 阶段基于 Graph 构建的 SAA `ReactAgent` 提供共享的检查点与中断恢复内核。

本 Change 是三阶段串行计划的**第 2 阶段**：
- **前置依赖**：必须先完成第 1 阶段 `durable-saa-chatclient`（已建立 `agentscope-durable-adapter-harness-saa` 模块、局部 Boot `4.2.0` / Spring AI `2.1.0` BOM 以及 `io.agentscope.durable.saa.common` 公共桥接层）。
- **下游承载**：本 Change 建立的 `io.agentscope.durable.saa.graph` 检查点保存器（`DurableGraphCheckpointSaver`）、`OverAllState` 序列化桥接与 `InterruptionMetadata` ↔ Durable `WaitCondition` 交互桥接将被第 3 阶段 `durable-saa-reactagent` 直接复用。

## What Changes

- **模块依赖扩展（保持 SAA 可选与类加载隔离）**：
  - 在 `agentscope-durable/durable-adapters/durable-adapter-harness-saa/pom.xml` 的 `<dependencyManagement>` 中导入 `com.alibaba.cloud.ai:spring-ai-alibaba-bom:${spring-ai-alibaba.version}`（`2.1.0.1`）。
  - 追加 `<optional>true</optional>` 依赖 `com.alibaba.cloud.ai:spring-ai-alibaba-graph-core`（不得破坏 `common` 与 `chatclient` 包对 `com.alibaba.cloud.ai.*` 的零依赖隔离）。
- **实现 Durable 托管的 SAA Graph 检查点内核（`io.agentscope.durable.saa.graph`）**：
  - 实现 `DurableGraphCheckpointSaver`（实现 SAA `com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver`）：以 `SessionBackend` 作为唯一事实源，从 `HarnessContext.initialFrame().checkpoint()` 水合历史检查点栈，在每次节点/Superstep 切换触发 `put(RunnableConfig, Checkpoint)` 时执行租约 Fencing 校验并原子提交至 `HarnessContext.commit(...)`，同步记录 `StepChange`。
  - 实现 `GraphCheckpoint`（`stateVersion="saa-graph-v1"`）与 `GraphStateBridge`：复用 SAA `SpringAIJacksonStateSerializer`（或 SAA 2.1 `checkpoint-v1` 官方 Jackson 3 状态序列化器）配合 Change 1 的 `DurableJacksonBridge`，将 SAA `Checkpoint`（`id`、`nodeId`、`nextNodeId`、`OverAllState`、增量/元数据字段）无损序列化为符合 Durable 约束的 Jackson 2 `JsonNode`。
- **实现 `SaaGraphAdapter`（实现 `HarnessAdapter`）**：
  - 默认声明 `stateVersion="saa-graph-v1"`、`RecoveryBoundary.CHECKPOINT`（诚实反映任意 Java `NodeAction` 节点在超步边界可恢复、节点内部副作用不可透明重放的真实契约）、`EventDelivery.DELTA`、`externalTools` 默认 `false`（配置可选的 Hands 工具桥接器时允许声明 `true`）、`inputContentTypes=["text","image","audio","video"]`。
  - 采用**严格 Factory-of-Builder 契约**（`Function<GraphBinding, StateGraph>` + 可选 `CompileConfig` 自定义器、输入/输出映射器）：每次调用由适配器注入调用级 `DurableGraphCheckpointSaver` 并编译图；检测到用户在 `CompileConfig` / `SaverConfig` 中配置了任何外部 `BaseCheckpointSaver`（如 `MemorySaver`/`RedisSaver`/`MysqlSaver`/`PostgresSaver`/`MongoSaver`/`FileSystemSaver`）时 **fail-fast** 抛出 `DurableException(Code.INVALID)`。
  - **Human-in-the-Loop 中断恢复**：拦截 `interruptBefore`/`interruptAfter`、动态中断或 `HumanInTheLoopHook` 产出的 `InterruptionMetadata`（含 `ToolFeedback` 审批列表或通用人工审阅节点），发射 `interaction.requested` 并将 Turn 挂起为 `WAITING` + `WaitCondition("interaction:<id>", 0)`；收到 `turn.respond(requestId, interactionId, value)` 后跨重启重建反馈对象、通过 `RunnableConfig.HUMAN_FEEDBACK_METADATA_KEY` 注入并从精确节点续跑，消费信号并发射 `interaction.resolved`。
  - **流式输出与运行控制**：消费 `CompiledGraph.stream(...)` 产生的 `StreamingOutput` 与 `NodeOutput`，发射 `LiveEvent`（`message.started`/`message.delta`/`thinking.delta`）与节点/最终 `PublicEvent`（`message.completed`）；在每个超步 `put` 边界与完成前处理 `draining()`、`PAUSING`→`PAUSED`、`cancel`、`steer`/`inject`（通过可配置的 `GraphSteerHandler` 注入 `OverAllState` 并消费信号）以及 `settle(FAILED/CANCELLED)` 清理未结清中断与运行态。
  - **可选 Hands 工具桥接支持**：提供可复用的 `DurableGraphToolSupport` 辅助，允许在图节点（如 `LlmNode`/`ToolNode`）内接入 Change 1 的 `DurableToolRouter` 与 Hands 外部执行挂起。
- **实现 Backend-only `restore`/`fork`（`NativeCheckpointCodec`）**：
  - 实现 `GraphCheckpointCodec` 与 `GraphCheckpoints`，接入 `DurableRuntime.Builder.checkpoints(...)`，在不构造/编译 `StateGraph` 或调用模型的情况下校验已结清的 `GraphCheckpoint`、重绑定目标 `ThreadKey`（含 SAA `Checkpoint` 关联的 `threadId`）并支持 `thread.restore()`、`thread.fork()`、`thread.forkSession()`。
- **离线验证、示例与文档**：
  - 离线单测、节点崩机恢复测试、HITL 跨重启审批测试、并行分支/条件路由恢复测试、双 JVM 进程重启恢复测试以及纯 Spring AI 类加载隔离回归测试。
  - 在 `agentscope-examples/durable/integrated/saa-graph/` 下新增离线可运行的 SAA Graph Durable 示例（演示多节点 + HITL 中断 + 双 JVM 进程重启续跑，零 API Key）。
  - 扩展 `docs/dev/zh/docs/durable/adapters/spring-ai.md` 与 `docs/dev/en/docs/durable/adapters/spring-ai.md` 增加 SAA Graph 章节，更新示例索引。

## Capabilities

### New Capabilities

- `durable-saa-graph-harness`: 基于 Spring AI Alibaba 2.1 `StateGraph`/`CompiledGraph` 的 Durable `HarnessAdapter` 能力（可选依赖隔离、严格 Factory-of-Builder 与外部 Saver 冲突拦截、基于 `HarnessContext` 的 `BaseCheckpointSaver` 超步持久化、`InterruptionMetadata` ↔ Durable `WaitCondition` HITL 审批闭环、流式 `StreamingOutput` 预览、Turn 运行控制、可选 Hands 节点工具桥接以及 Backend-only `restore`/`fork`）。

### Modified Capabilities

<!-- 无现有 main spec 变更；纯增量扩展 durable-adapter-harness-saa 模块，复用 Change 1 的 durable-spring-ai-bridge 契约且不改变其行为 -->

## Impact

- **代码影响范围**：
  - 扩展模块：`agentscope-durable/durable-adapters/durable-adapter-harness-saa/`（`pom.xml` 新增 `<optional>true</optional>` SAA Graph 依赖；新增 `io.agentscope.durable.saa.graph.*` 包及测试）
  - 新增示例：`agentscope-examples/durable/integrated/saa-graph/`（同步注册到 `agentscope-examples/durable/integrated/pom.xml`）
  - 更新文档：`docs/dev/zh/docs/durable/adapters/spring-ai.md`、`docs/dev/en/docs/durable/adapters/spring-ai.md`、`docs/dev/{zh,en}/docs/durable/examples/catalog.md`
  - **不改动**：`durable-runtime`、`durable-worker`、`agentscope-core`、`agentscope-harness`、`agentscope-dependencies-bom`、`agentscope-distribution/agentscope-all`、`io.agentscope.durable.saa.chatclient` 公开行为。
- **依赖影响**：
  - 在 `durable-adapter-harness-saa/pom.xml` 新增 `com.alibaba.cloud.ai:spring-ai-alibaba-bom:2.1.0.1` 导入与 `<optional>true</optional>` 的 `spring-ai-alibaba-graph-core`；纯 Spring AI `ChatClient` 用户不引入 SAA Graph 仍可无报错运行。
- **硬约束遵循**：
  - 零 Managed Agents 依赖；不引入新 Client 门面；不做向后兼容/旧格式降级；Java 17 无 preview 特性；保留 Apache 2.0 License 头与 Spotless 格式。
