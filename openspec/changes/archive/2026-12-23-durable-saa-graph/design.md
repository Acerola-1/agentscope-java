# Design: `durable-saa-graph`（SAA `2.1.0.1` `StateGraph` / `CompiledGraph` 适配）

## Context

详见 `proposal.md` 的背景说明。本 Change 是三阶段计划的**第 2 阶段**，直接构建在已完成的第 1 阶段 `durable-saa-chatclient` 之上：
- **复用的已有组件**（来自 Change 1）：
  - `agentscope-durable/durable-adapters/durable-adapter-harness-saa` 模块及其局部 Spring Boot `4.2.0` / Spring AI `2.1.0` BOM 管理。
  - `io.agentscope.durable.saa.common` 中的 `DurableJacksonBridge`、`SpringAiMessages`、`SpringAiToolResults`、`SpringAiMessageEvents`、`SpringAiToolEvents`、`DurableToolRouter`、`SpringAiErrorClassifier`。
- **必须保留的不变量**：
  - `io.agentscope.durable.saa.common` 与 `io.agentscope.durable.saa.chatclient` 严禁引入任何 `com.alibaba.cloud.ai.*` 依赖，确保纯 Spring AI 用户在没有 SAA Graph JAR 时零类加载错误。
  - 本 Change 设计的 `io.agentscope.durable.saa.graph` 核心组件（`DurableGraphCheckpointSaver`、`GraphCheckpoint`、`GraphStateBridge`、`GraphInterruptionBridge`、`GraphEventMapper`）必须保持清晰可扩展，供第 3 阶段 `durable-saa-reactagent` 直接复用，避免重复造轮子。
- **SAA `2.1.0.1` Graph Core 关键机制（实现前须通过 `javap` 复核字节码）**：
  - 坐标：`com.alibaba.cloud.ai:spring-ai-alibaba-graph-core:2.1.0.1`（通过 `spring-ai-alibaba-bom:2.1.0.1` 管理），标记 `<optional>true</optional>`。
  - 核心类型：`StateGraph`、`CompiledGraph`、`CompileConfig`、`SaverConfig`、`RunnableConfig`（含 `threadId`、`checkPointId`、`HUMAN_FEEDBACK_METADATA_KEY`）、`OverAllState`、`NodeOutput`、`StreamingOutput`、`InterruptionMetadata`（含 `ToolFeedback` / `FeedbackResult`）、`BaseCheckpointSaver`（`list`/`get`/`put`/`release`/`Tag`）、`Checkpoint`、`StateSerializer` / `SpringAIJacksonStateSerializer`（Jackson 3 + `checkpoint-v1`）。

## Goals / Non-Goals

**Goals:**
- 让 SAA `StateGraph` / `CompiledGraph` 以 `SessionBackend` 作为**唯一检查点事实源**，杜绝“SAA 外部 Saver 与 Durable Backend 两套持久化打架”。
- 在每个图超步（superstep / 节点边界）将 SAA `Checkpoint` 与 Durable `Commit.checkpoint` + `StepChange` 原子绑定，受 Durable 租约 Fencing 保护。
- 原生桥接 SAA `InterruptionMetadata`（静态 `interruptBefore`/`interruptAfter` 与动态中断）到 Durable `interaction.requested` / `WaitCondition` / `turn.pendingInteractions()` / `turn.respond()`，实现跨进程重启的人工审批恢复。
- 为第 3 阶段 `durable-saa-reactagent` 提供可直接复用的 Graph 检查点、中断与流式执行内核。

**Non-Goals:**
- 本 Change **不引入** `spring-ai-alibaba-agent-framework` 或 `ReactAgent` 代码（属于 Change 3）。
- 本 Change **不对任意用户 `NodeAction` Java Lambda 内部的多步副作用做透明重放承诺**——如实声明 `RecoveryBoundary.CHECKPOINT`（超步节点边界），用户如需工具级精确恢复或 Hands 分离，可选用本 Change 提供的 `DurableGraphToolSupport` 或第 3 阶段的 `SaaReactAgentAdapter`。
- 本 Change **不支持** SAA Graph 的外部持久化 Saver（如 `RedisSaver`/`MysqlSaver`）与 Durable 并行双写；检测到外部 Saver 必须 fail-fast 拒绝。

## Decisions

### Decision 1: 以 `DurableGraphCheckpointSaver` 统一两套 Checkpoint 体系
- **选择**：实现 `DurableGraphCheckpointSaver implements BaseCheckpointSaver`（包内/可复用类，供 Change 3 复用）：
  - **单一事实源原则**：Durable `SessionBackend` 是唯一持久存储；`DurableGraphCheckpointSaver` 在每次 `execute(context)` 时作为调用级实例构造，启动时从 `context.initialFrame().checkpoint()` 水合当前 Thread 的检查点历史栈（`List<SerializedGraphCheckpoint>`），不读写任何外部 Redis/MySQL/本地文件。
  - **超步原子提交与 Fencing 协同**：
    - `CompiledGraph` 每完成一个超步节点会回调 `put(RunnableConfig config, Checkpoint checkpoint)`。
    - `put(...)` 内部依次执行：
      1. 调用 `context.check()` 校验租约与中断状态；
      2. 通过 `GraphStateBridge`（底层委托 SAA `SpringAIJacksonStateSerializer` 或用户提供的 Jackson 3 `StateSerializer` + Change 1 的 `DurableJacksonBridge`）把 `Checkpoint` 序列化为规范 JSON，并校验 `DurableJson.requirePortableNumbers(...)`；
      3. 检测运行控制（`context.verifyControl()` 与 `context.draining()`）：
         - 若 `cancellationRequested == true`：不推进下一个节点，立即抛出内部 `DurableGraphStopException(CANCELLED)` 交由 `settle(CANCELLED)`；
         - 若 `status == PAUSING`：把刚完成的节点检查点连同 `TurnStatus.PAUSED` 原子提交后抛出 `DurableGraphStopException(PAUSED)` 干净退出；
         - 若 `context.draining()`：把刚完成的节点检查点以 `TurnStatus.RUNNING` 原子提交后抛出 `DurableGraphStopException(DRAINING)` 让出租约（不暂停 Turn）；
         - 正常推进：原子提交 `Commit`（更新 `GraphCheckpoint`、`StepChange(runId, stepId, COMPLETED, ...)`、本节点产生的公开消息事件、`TurnStatus.RUNNING`）。若租约已过期，`context.commit(...)` 直接抛 `DurableException(FENCED)` 阻断后续节点执行！
  - **`get` / `list` / `release` 语义**：
    - `list(config)` 按 SAA `BaseCheckpointSaver` 约定的顺序（最新在前或与 `MemorySaver` 字节码一致，Task 1.2 用 `javap` 核对 `MemorySaver` 精确顺序！）返回当前 Thread 已提交的 `Checkpoint` 列表；
    - `get(config)` 若 `config.checkPointId()` 指定则精确匹配，否则返回栈顶最新 `Checkpoint`；
    - `release(config)` 仅返回 `Tag` 快照，**绝不清空**已持久化的多轮 Thread 历史（除非显式配置 `releaseOnTurnComplete=true` 用于无状态单次工作流）。
  - **冲突检测（Fail-Fast）**：
    - 适配器构造 `CompileConfig` 时检查用户提供的 `CompileConfig` / `SaverConfig` / `compileConfigCustomizer`：若已存在任意非空的 `BaseCheckpointSaver`（包括 `MemorySaver`），或者配置了外部 `CheckpointBlobStore` / `externalCheckpointKeys` / `deltaCheckpointKeys` / `appendDeltaCheckpointKeys` / `checkpointDeltaReaders`，立即抛出 `DurableException(Code.INVALID, ...)` 防止外部写入绕过 Durable 事务与租约 Fencing。
- **备选方案及放弃原因**：
  - *方案 B（允许用户挂 `RedisSaver`/`MysqlSaver`，Durable 只存一个 `threadId` 指针）*：当旧 Brain 失去 Durable 租约时，仍可继续写 Redis/MySQL，彻底破坏 Fencing；同时 `thread.restore()`/`fork()` 无法与 Durable 后端事务保持原子一致。

### Decision 2: `OverAllState` 序列化与 `GraphCheckpoint` 结构（`stateVersion = "saa-graph-v1"`）
- **选择**：
  - `GraphCheckpoint` JSON 信封结构：
    ```json
    {
      "format": "saa-graph-v1",
      "durableThreadId": "namespace:sessionId:threadId",
      "saaThreadId": "namespace:sessionId:threadId",
      "checkpointSchema": "checkpoint-v1",
      "checkpoints": [
        {
          "id": "cp-1",
          "nodeId": "nodeA",
          "nextNodeId": "nodeB",
          "state": { "...SpringAIJacksonStateSerializer serialized OverAllState..." },
          "metadata": { "...SAA checkpoint-v1 incremental/offload metadata if any..." }
        }
      ],
      "historyLimit": 64,
      "turnState": null
    }
    ```
  - **状态序列化**：默认使用 SAA 2.1 自带的 `SpringAIJacksonStateSerializer`（Jackson 3，原生支持 Spring AI `Message` / `MessagePart` 与 SAA `OverAllState`），允许高级用户通过 `SaaGraphAdapter.Builder.stateSerializer(...)` 注册额外 Jackson 3 Module/子类型来序列化自定义领域 POJO；若遇到不可 JSON 序列化的对象或非可移植数字，在提交前显式失败（`DurableException(Code.INVALID)`）而非静默丢数据。
  - **检查点窗口裁剪与内存边界**：`GraphCheckpoint.checkpoints` 默认保留最近 `N` 条超步快照（默认 64，可配置）以确保单次 `Commit` 不触碰 Durable 16 MiB HTTP 协议上限；同时保证每轮 Turn 结清后的最新完整基线（full snapshot，不依赖已裁剪的增量 delta）始终完整可水合。若 SAA `2.1.0.1` 使用 `checkpoint-v1` 增量消息 delta，需在 `GraphStateBridge` 明确处理增量合并或在裁剪点物化为完整基线（Task 1.2 核对字节码后定稿）。
  - **`turnState`**：运行中记录 `turnId`、`appliedInputMessageId`、`appliedSignalIds`、`pendingInterruption`、`pendingExternalTools`、`nodeMessageVersions`；Turn 终态（`SUCCEEDED` 或 `settle(FAILED/CANCELLED)`）置为 `null`。

### Decision 3: `InterruptionMetadata` ↔ Durable `WaitCondition` / `pendingInteractions()` 双向桥接
- **选择**：在 `GraphInterruptionBridge` 中实现完整 HITL 闭环（同时供 Change 3 `ReactAgent` 的 `HumanInTheLoopHook` 复用）：
  1. **捕获中断**：
     - 驱动 `CompiledGraph.stream(inputOrNull, runnableConfig)`，捕获流中产出的 `InterruptionMetadata`（或 `NodeOutput` 中携带的中断实例）。
     - 若 `InterruptionMetadata.toolFeedbacks()` 非空：
       - 为每条待审批工具生成确定性 `interactionId = "saa-hitl:" + DurableJson.hash(List.of(turnId, checkpointId, nodeId, index, feedback.getId()))`；
       - 发射 `interaction.requested` 公开事件（`id`、`kind="external_execution"`、`status="pending"`、`automatic=false`、`call` 携带 `callId`/`name`/`arguments`/`nodeId`；说明：由于 Durable `protocol/schema.json` 与 `TransactionalSessionBackend` 仅允许 `"confirmation"` 或 `"external_execution"` 且 `"confirmation"` 仅接收布尔载荷，`ToolFeedback` 改参/拒绝/响应 JSON 统一映射为 `"external_execution"`）。
       - 当存在多条并行待审批工具时，按稳定顺序逐条等待（或收集全部 `interaction:<id>` 信号直到齐备；首批检查未齐备的下一个 `interactionId` 并设置 `WaitCondition("interaction:" + nextMissingId, 0)`，确保完全兼容 Durable 现有 `WaitCondition` 单 key 唤醒机制，无需改动 `durable-runtime`！）。
     - 若是通用图节点人工审阅中断（`toolFeedbacks` 为空，如静态 `interruptBefore("humanReview")`）：
       - 生成确定性 `interactionId = "saa-node:" + DurableJson.hash(List.of(turnId, checkpointId, nodeId))`；
       - 发射 `interaction.requested`（`kind="external_execution"`、`status="pending"`、`automatic=false`、`call` 携带 `nodeId` 与中断摘要元数据；以兼容结构化 `statePatch` / 响应载荷并满足 `protocol/schema.json`）；
       - 提交 `TurnStatus.WAITING` + `WaitCondition("interaction:" + interactionId, 0)`。
  2. **跨重启恢复与反馈重建**：
     - 下次 `execute(context)` 发现 `turnState.pendingInterruption != null`：
       - 从 `frame.signals()` 检查对应 `interaction:<id>` 信号是否已全部到达；未齐备则维持 `WAITING` 等待下一缺失 `interactionId`；
       - 全部到达后，解析每个 `Signal.value()`：
         - 布尔值 `true` / `false` → 映射为 `ToolFeedback` 的 `APPROVED` / `REJECTED`（或通用中断批准/拒绝）；
         - 结构化 JSON 对象（如 `{"decision": "EDITED", "arguments": {...}, "description": "..."}` 或 `{"decision": "REJECTED", "reason": "..."}` 或自定义状态补丁 `{"statePatch": {...}}`）→ 映射为 `FeedbackResult.EDITED`/`REJECTED`/`APPROVED` 或通用反馈负载；
       - 构造新的 `InterruptionMetadata` 反馈对象，挂载到 `RunnableConfig.builder().threadId(saaThreadId).addMetadata(RunnableConfig.HUMAN_FEEDBACK_METADATA_KEY, resolvedFeedback).build()`；
       - 在同一恢复提交中消费信号（`consumedSignals`）、发射 `interaction.resolved`、清空 `pendingInterruption`，然后以 `null`（或 SAA 2.1 恢复契约指定的续跑参数）调用 `CompiledGraph.stream(...)` 从精确断点继续执行！

### Decision 4: 输入/输出映射、`StreamingOutput` 实时预览与 `steer`/`inject` 语义
- **选择**：
  - **可插拔输入输出映射器**：
    - `GraphInputMapper`（默认实现）：将 `DurableMessages.Input` 转为 Spring AI `UserMessage`（复用 `SpringAiMessages`），写入默认状态键 `Map.of("input", text, "messages", List.of(userMessage))`（用户可自定义键名或映射函数以适配任意 `StateGraph` 入口 schema）。
    - `GraphOutputMapper`（默认实现）：从最终 `OverAllState` 提取最后一条 `AssistantMessage`（或指定输出键的文本/JSON），通过 `SpringAiMessages` 投影为公开 `DurableMessages.Message` 作为 `message.completed` 与 `Commit.output`。
  - **流式预览（`GraphEventMapper`）**：
    - 订阅 `CompiledGraph.stream(...)`（在 Durable 工作线程阻塞消费 `blockLast()`，严禁阻塞事件循环线程）。
    - 遇到 `StreamingOutput`：按 `(turnId, nodeId, superstepIndex)` 确定性派生逻辑 `messageId`，维护 `attempt`/`revision`，即时调用 `context.publish(...)` 发送 `message.started`、`message.delta`（以及按 `ThinkingPolicy` 控制的 `thinking.delta`）。
    - 遇到普通 `NodeOutput`（非 `StreamingOutput`、非 `InterruptionMetadata`）：在节点完成时若产出新助理消息，随超步 `put` 原子提交 `message.completed`。
  - **`steer` / `inject` 处理（`GraphSteerHandler`）**：
    - 遵循 `TransactionalSessionBackend` 约束（提交 `SUCCEEDED` 前 `pendingInputs` 必须清空）。
    - 在每个超步边界及图结束前检查 `context.pendingInputs()`：若存在未消费的 `input:steer` / `input:inject` 信号，调用 `GraphSteerHandler`（默认将新输入追加到 `OverAllState` 的 `messages` 键并通过 `compiledGraph.updateState(...)` / 下一次续跑生效，并在提交时写入 `consumedSignals`）；若图已完成但到达了新 `steer`，按可配置策略（默认以新状态再跑一轮或消费后结清）确保绝不遗漏用户输入也不触发后端 `CONFLICT`。

### Decision 5: 可选 Hands 工具桥接（`DurableGraphToolSupport`）
- **选择**：
  - 为 `SaaGraphAdapter.Builder` 提供可选的 `.executors(Map<String, String>)` / `.toolBindings(Collection<ToolBinding>)`：
    - 配置后 `capabilities().externalTools()` 返回 `true`；
    - 通过 `GraphBinding.toolCallingManager()` / `GraphBinding.toolRouter()` 向用户的图工厂暴露调用级受 Fencing 保护的 `DurableToolCallingManager`（复用 Change 1 的实现），用户可直接注入到 SAA `LlmNode` / `ToolNode` 或自定义节点内；
    - 当节点内触发路由到 Hands 的工具调用时，挂起 Turn 并提交 `Commit.tools`，待 Hands 返回终端 `ExecutionResult` 后在下一轮 `execute` 通过 `AppliedResult` 应用结果并续跑图节点。

### Decision 6: Backend-only `GraphCheckpointCodec` & `GraphCheckpoints`（`restore`/`fork`）
- **选择**：
  - `GraphCheckpointCodec` 实现 `NativeCheckpointCodec`（`harnessType() = "saa-graph"`），负责校验 `saa-graph-v1` 检查点结构与 `settled` 语义（`turnState == null` 且无未决中断）。
  - `GraphCheckpoints` 实现 `BiFunction<SessionBackend, CheckpointRestore, CommitReceipt>`：
    - 校验 `snapshot.settled()`、`metadata.verify(...)`、`stateVersion = "saa-graph-v1"` 以及 `turnState == null`（否则抛 `CONFLICT`）；
    - 深拷贝 `GraphCheckpoint`，将 `durableThreadId`、`saaThreadId` 以及各条 `Checkpoint` 内关联的线程标识重绑定为目标 `ThreadSpec`，通过 `backend.restore(new Restoration(..., List.of(), resources, createSession))` 原子落库。

## Risks / Trade-offs

- **[Risk] SAA `2.1.0.1` 的 `BaseCheckpointSaver`、`Checkpoint`、`CompiledGraph.stream` 与 `InterruptionMetadata` 精确 API 签名可能与 1.x 资料存在差异**（尤其是 `checkpoint-v1` 增量机制、`StateSerializer` 构造方式、`OverAllState` 内部类型、`Flux<NodeOutput>` vs `AsyncGenerator<NodeOutput>` 返回类型）→ **Mitigation**：`tasks.md` Task 1.2 要求执行模型先配置 `<optional>true</optional>` 依赖并运行 `javap` 逐类核对 `spring-ai-alibaba-graph-core:2.1.0.1` 真实签名后再编码，禁止照抄 1.x 过时 API。
- **[Risk] `StateGraph` 节点包含用户自定义不可序列化对象导致 `SpringAIJacksonStateSerializer` 失败** → **Mitigation**：允许用户注册自定义 Jackson 3 `StateSerializer` 扩展，并在序列化失败时抛出带清晰 key 名称的 `DurableException(Code.INVALID)`；文档中明确列出 `OverAllState` 状态值必须可 JSON 序列化。
- **[Risk] 并行分支（Parallel Nodes）在 SAA Graph 中并发回调 `BaseCheckpointSaver.put(...)`** → **Mitigation**：`DurableGraphCheckpointSaver` 内部使用互斥锁串行化同一调用内的状态更新与 `HarnessContext.commit(...)`（注意 `HarnessContext.commit` 本身带 `ReentrantLock`，saver 需保护内存检查点栈与 `expectedRevision` 同步），并在单元测试中显式覆盖并行分支恢复场景。
- **[Risk] SAA `checkpoint-v1` 增量保存与历史裁剪冲突** → **Mitigation**：保留的检查点列表在裁剪最老条目时必须保证留存的最早基线已物化完整 `OverAllState`，并在 `GraphCheckpoints` 的 `restore`/`fork` 单测与双 JVM 测试中验证重建后状态完全一致。
- **[Risk] 任意 `NodeAction` 内部产生非幂等外部副作用后进程在 `put()` 之前崩溃** → **Mitigation**：诚实声明 `RecoveryBoundary.CHECKPOINT` 并在文档中清晰告知边界（重跑该节点）；需要工具级精确恢复的场景引导使用 `DurableGraphToolSupport` 或 Change 3 的 `SaaReactAgentAdapter`。
