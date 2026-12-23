# Design: `durable-saa-reactagent`（SAA `2.1.0.1` `ReactAgent` 适配）

## Context

详见 `proposal.md` 的背景说明。本 Change 是三阶段串行计划的**第 3 阶段（收官阶段）**，直接复用前两个阶段在同一模块 `agentscope-durable/durable-adapters/durable-adapter-harness-saa` 中沉淀的全部基础设施：
- **复用 Change 1（`io.agentscope.durable.saa.common`）**：`DurableJacksonBridge`、`SpringAiMessages`、`SpringAiToolResults`、`SpringAiMessageEvents`、`SpringAiToolEvents`、`DurableToolRouter`、`LocalToolRecovery`、`SpringAiErrorClassifier`。
- **复用 Change 2（`io.agentscope.durable.saa.graph`）**：`DurableGraphCheckpointSaver`、`GraphCheckpoint`、`GraphStateBridge`、`GraphInterruptionBridge`、`GraphEventMapper`、`GraphCheckpointCodec`。
- **必须保持的三层类加载隔离**：
  - `common` & `chatclient` → 零 `com.alibaba.cloud.ai.*` 依赖；
  - `graph` → 仅依赖 `spring-ai-alibaba-graph-core`，零 `com.alibaba.cloud.ai.graph.agent.*` 依赖；
  - `reactagent` → 可同时依赖 `common`、`graph` 与 `<optional>true</optional>` 的 `spring-ai-alibaba-agent-framework:2.1.0.1`。
- **SAA `2.1.0.1` `ReactAgent` 关键机制（实现前须通过 `javap` 复核字节码）**：
  - 坐标：`com.alibaba.cloud.ai:spring-ai-alibaba-agent-framework:2.1.0.1`（由 `spring-ai-alibaba-bom:2.1.0.1` 管理），标记 `<optional>true</optional>`。
  - 核心类型：`ReactAgent`、`ReactAgent.Builder`（`.name(...)`、`.model(...)`、`.tools(...)`、`.saver(...)`、`.hooks(...)`、`.interceptors(...)`）、`Hook` / `AgentHook` / `ModelHook`、`HumanInTheLoopHook`、`SummarizationHook`、`ModelInterceptor`、`ToolInterceptor`（`interceptToolCall(ToolCallRequest, ToolCallHandler)`）、`ToolCallRequest`、`ToolCallResponse`、`ModelCallHandler`、`InterruptionMetadata` / `ToolFeedback`。
  - SAA `2.1.0.1` 增强特性：在 `ChatClient` Advisors 执行之后从最终请求派发工具、支持同批混合 `APPROVED`/`EDITED`/`REJECTED` 工具审批以及在 Provider 缺失或重复 `toolCallId` 时保持独立审批映射。

## Goals / Non-Goals

**Goals:**
- 为 SAA `ReactAgent` 提供与 `AgentScopeAdapter.forReAct(...)` 同等级别的 Durable 保证：`RecoveryBoundary.TOOL_BOUNDARY`、`EventDelivery.DELTA`、`externalTools = true`、HITL 混合审批批处理、本地工具 `SAFE`/`NEVER`/`UNKNOWN` 真实恢复与 Backend-only `restore`/`fork`。
- 最大限度复用 Change 2 的 `DurableGraphCheckpointSaver` 与 `GraphInterruptionBridge`，避免重复实现图状态持久化与中断恢复代码。
- 完整保留用户配置的 SAA `Hooks`（如 `SummarizationHook`、`HumanInTheLoopHook`）与自定义 `ModelInterceptor`/`ToolInterceptor`。

**Non-Goals:**
- 本 Change **不引入**独立 Spring Boot Auto-Configuration Starter。
- 本 Change **不实现** Durable 异步子 Agent 编排（`DurableSubagentTools` / `RemoteSubagentAdapter` 编排），留作后续独立演进。
- 本 Change **不改动** `durable-runtime`、`durable-worker`、`agentscope-core`、`agentscope-harness`、`chatclient` 与 `graph` 已有公开 API。

## Decisions

### Decision 1: 复用 Graph Checkpoint 内核 + 在 `ReactAgent` 拦截器层升级为 `TOOL_BOUNDARY`
- **选择**：
  - `ReactAgentCheckpoint`（`stateVersion = "saa-reactagent-v1"`）在结构上组合/包装 Change 2 的 `GraphCheckpoint`（承载 SAA `ReactAgent` 底层图引擎的 `Checkpoint` 栈与 `OverAllState`，包括 `messages` 历史和 `SummarizationHook` 压缩后的状态），并额外在 `turnState` 中维护工具边界状态：
    - `turnId`、`iteration`、`appliedInputMessageId`、`appliedSignalIds`
    - `committedModelSteps`：已落盘模型回复索引（`stepKey -> committedAssistantMessageDigest`），确保在工具挂起或崩溃恢复时跳过重复 LLM 请求；
    - `toolLedger`：逐 `callId`（以及 Provider 缺失/重复 ID 时按 `(stepKey, batchIndex)` 生成的规范稳定 ID）记录 `name`、`frozenArguments`、`kind`（`EXTERNAL_HANDS` / `LOCAL_SAFE` / `LOCAL_NEVER` / `APPROVAL`）、`dispatched`、`executionId`、`status`、`result`；
    - `pendingInterruption`：复用 Change 2 的中断等待状态。
  - 在每次 `execute(context)` 时：
    1. 构造调用级 `DurableGraphCheckpointSaver`（绑定当前 `HarnessContext` 和 `ReactAgentCheckpoint` 回调）；
    2. 调用用户工厂 `factory.apply(binding)` 获得新鲜的 `ReactAgent.Builder`；
    3. **冲突检测（Fail-Fast）**：检查 `ReactAgent.Builder` 是否已配置了外部 `BaseCheckpointSaver` 或底层 `ChatModel`/`ChatClient` 挂载了冲突的 `SessionMemoryAdvisor`/`ChatMemory`；若检测到冲突立即抛出 `DurableException(Code.INVALID)`；
    4. 注册冻结 `ToolBinding` 对应的外部占位 `ToolCallback`（或校验 `Map<String, String> executors` 中声明的工具名已在 `ReactAgent.Builder` 存在，缺失则抛 `DurableException(Code.INCOMPATIBLE)`）；
    5. 注入：
       - `.saver(durableGraphCheckpointSaver)`
       - `ReactAgentDurableModelInterceptor`（置入拦截器链外层控制推理边界）
       - `ReactAgentDurableToolInterceptor`（置入工具拦截器链核心位置控制工具执行边界）
    6. 构建 `ReactAgent` 并通过流式入口（`stream(...)` / 底层 `CompiledGraph.stream(...)`，以 Task 1.2 `javap` 核实的 SAA `2.1.0.1` 精确流式方法为准）驱动执行。
- **备选方案及放弃原因**：
  - *方案 B（直接把 `ReactAgent` 当黑盒交给 `SaaGraphAdapter` 跑）*：无法在 `ToolNode` 内逐工具拦截实现 Brain–Hands 外部工具路由（`externalTools=true`）和本地工具 `SAFE`/`NEVER`/`UNKNOWN` 对账，恢复边界只能停留在粗粒度 `CHECKPOINT`。
  - *方案 C（弃用 `ReactAgent` 的底层图，自己重写一个 ReAct 循环调用模型）*：会丢失 `ReactAgent` 自身的 `SummarizationHook`、`HumanInTheLoopHook`、`ModelInterceptor`/`ToolInterceptor` 生态价值，违背“替换底层 harness 为 SAA ReactAgent”的核心目标。

### Decision 2: `ReactAgentDurableModelInterceptor` 的模型边界控制与防重复计费
- **选择**：实现 `ReactAgentDurableModelInterceptor extends ModelInterceptor`：
  - **调用前检查**：
    1. 执行 `context.check()` 与 `context.verifyControl()`；若 `cancellationRequested` 立即抛出受控终止异常转入 `settle(CANCELLED)`；若 `status == PAUSING` 原子提交当前检查点与 `TurnStatus.PAUSED` 后干净退出；若 `context.draining()` 原子提交检查点（保持 `RUNNING`）后让出租约；
    2. 检查 `context.pendingInputs()`：若有未消费的 `input:steer` / `input:inject`，将其作为新 `UserMessage` 注入本轮模型请求的上下文/状态，并在随后的检查点提交中标记 `consumedSignals`；
    3. 计算确定性 `stepId` 与幂等键（基于 `threadKey + turnId + iteration`），当请求元数据/选项支持自定义 header 时写入 `Idempotency-Key`（不覆盖用户显式设置的幂等头）；
    4. 发射 `model.call.started` 公开事件与 `StepChange(runId, stepId, RUNNING, REASONING)`。
  - **防重复计费与结果落盘**：
    - 如果恢复时该 `(turnId, iteration)` 的模型响应已经写入 `ReactAgentCheckpoint`（即上次是在模型返回后、工具执行前/中崩溃的），从检查点直接重放已提交的 `ModelResponse` 而**不发起第二次 LLM 调用**；
    - 新模型调用返回后，提取 `TokenUsage`、规范化可能缺失或重复的 `toolCallId`（按 `(turnId, iteration, callIndex)` 兜底生成稳定合成 ID 并记录映射，确保 `ExecutionRequest.executionId` 与混合审批项唯一确定），记录 `model.call.completed`、`StepChange(COMPLETED)`、`message.completed` 与更新后的 `ReactAgentCheckpoint`。

### Decision 3: `ReactAgentDurableToolInterceptor` 的三路工具分流与真实恢复
- **选择**：实现 `ReactAgentDurableToolInterceptor extends ToolInterceptor`：
  - 在 `interceptToolCall(ToolCallRequest request, ToolCallHandler handler)` 中按以下确定性优先级处理每个工具调用（`callId` 使用已规范化的稳定 ID）：
  1. **路径 A：路由到 Durable Hands 的外部工具（`executors` / `ToolBinding` 匹配）**：
     - 检查 `frame.tools()` 是否已存在该 `callId` 对应的终态 `ExecutionResult`：
       - **已终态（Hands 已完成，正在恢复应用）**：通过 Change 1 的 `SpringAiToolResults` 转为 `ToolCallResponse`，在当前检查点提交中附带 `AppliedResult(executionId, RunStepRef)`，写入 `toolLedger[callId].status = APPLIED`，直接返回该 `ToolCallResponse` 给 `ReactAgent`（绝不再次调用 `handler.call(request)` 或重新派发 Hands！）；
       - **尚未派发或仍在运行**：把本批次所有未派发的 Hands 工具汇总为 `List<ToolCall>`（带冻结 `binding` 摘要与 `origin` `RunStepRef`），原子提交 `ReactAgentCheckpoint` + `Commit.tools` + `TurnStatus.WAITING`（`waiting = null`），随后抛出内部受控 `DurableSuspendException` 中断 `ReactAgent` 执行并释放租约。
  2. **路径 B：本地工具已有已提交结果（同批多个工具，部分在崩溃前已完成）**：
     - 检查 `toolLedger[callId]`：若已记录终态结果（`SUCCEEDED`/`FAILED`），直接重放缓存的 `ToolCallResponse`，避免同一批里已完成的工具被重跑！
  3. **路径 C：本地进程内工具首次执行或崩溃后恢复**：
     - 查询冻结策略 `LocalToolRecovery.Replay`（`SAFE` / `NEVER`，默认 `NEVER`），并在首次派发时冻结写入 `toolLedger[callId]`（换机后即使新宿主修改配置仍沿用首次派发冻结的策略与参数）：
     - 若发现 `toolLedger[callId].dispatched == true` 但无结果（上次 Brain 在工具执行中途崩溃）：
       - 若 `frame.signals()` 中存在匹配该 `callId` 的 `WaitCondition.NATIVE_TOOL_RECONCILIATION` 对账信号：验证信号结构与终端状态，消费信号，写入 `toolLedger` 并提交 `tool.call.updated(reconciled=true, applied=true)`，返回核实后的 `ToolCallResponse`；
       - 若策略为 `Replay.SAFE`：使用冻结参数重新调用 `handler.call(request)`，提交结果并返回；
       - 若策略为 `Replay.NEVER`：发射 `tool.call.updated(UNKNOWN)`，提交 `ReactAgentCheckpoint` + `TurnStatus.WAITING` + `WaitCondition(WaitCondition.NATIVE_TOOL_RECONCILIATION, 0)`，抛出 `DurableSuspendException` 挂起等待宿主外部核实！
     - 若为首次派发（`dispatched == false`）：
       - 执行 `context.check()`，先原子提交 `toolLedger[callId].dispatched = true` + `tool.call.updated(RUNNING)`；
       - 调用 `handler.call(request)`；
       - 成功或业务异常返回后，将终态结果写入 `toolLedger[callId]` 并原子提交 `tool.call.updated(SUCCEEDED/FAILED, applied=true)`，返回 `ToolCallResponse`。
  - **多工具并行批处理注意事项**：
    - 如果同一轮模型返回了 `[handsToolA, handsToolB]` 两个外部工具，应该在一个原子 `Commit.tools` 中**一起提交全部待派发外部工具**（而不是提交完 A 就直接挂起导致 B 延迟一轮），因此适配器在进入工具节点前（或在拦截器读取当前 `AssistantMessage` 全部 `toolCalls` 时）预先识别本批所有需要派发的外部工具并一次批量提交 `Commit.tools`！这与 `AgentScopeAdapter` 和 `DurableRuntime.BatchDispatchExecutor` 的批量派发语义保持完全一致。

### Decision 4: 与 `HumanInTheLoopHook` 混合审批批处理的协同
- **选择**：
  - SAA `2.1.0.1` 的 `HumanInTheLoopHook`（以及 `@Tool(requiresConfirmation = true)`）在进入工具执行前产出携带多条 `ToolFeedback` 的 `InterruptionMetadata`。
  - 直接复用 Change 2 的 `GraphInterruptionBridge`，并针对 `ReactAgent` 增强两点：
    1. 审批项与规范化 `callId`（以及 `batchIndex`）绑定，即使底层 LLM Provider 漏填或重复 `toolCallId`，每项 `APPROVED` / `EDITED`（改写参数）/ `REJECTED` 决策仍严格一对一还原；
    2. 当用户通过 `turn.respond(...)` 批准并改写了某个 Hands 路由工具的参数后，恢复执行流进入 `ReactAgentDurableToolInterceptor` 时，派发到 Hands 的 `ToolCall.arguments` 自动使用审批修改后的参数，并冻结进 `toolLedger`！

### Decision 5: `ReactAgentCheckpointCodec` & `ReactAgentCheckpoints`（`restore`/`fork`）
- **选择**：
  - `ReactAgentCheckpointCodec` 实现 `NativeCheckpointCodec`（`harnessType() = "saa-reactagent"`），复用 Change 2 的 `GraphCheckpointCodec` 校验逻辑，并额外验证 `turnState == null`（无未决外部工具、无 `UNKNOWN` 本地工具、无待审批中断）。
  - `ReactAgentCheckpoints` 实现 `BiFunction<SessionBackend, CheckpointRestore, CommitReceipt>`，重绑定目标 `SessionKey`/`ThreadKey` 与 SAA `threadId` 后调用 `backend.restore(new Restoration(..., List.of(), resources, createSession))`，不构造 `ReactAgent` 或调用模型。

### Decision 6: 三形态总览文档与离线 Example
- **示例**：新增 `agentscope-examples/durable/integrated/saa-reactagent/`（纳入 `agentscope-examples/durable/integrated/pom.xml`，自身 POM 覆盖 `<spring.boot.version>4.2.0</spring.boot.version>` 并引入 `spring-ai-alibaba-agent-framework:2.1.0.1`），离线零 Key 演示“ReAct 推理 → 混合 HITL 审批 → Hands Sandbox 工具执行期间杀 Brain JVM → 第二 JVM 续跑应用结果并完成 Turn”完整端到端链路。
- **文档**：完善 `docs/dev/{zh,en}/docs/durable/adapters/spring-ai.md`，补全 SAA `ReactAgent` 章节以及 **ChatClient vs SAA Graph vs SAA ReactAgent 三形态选型与能力矩阵表**（对比 `stateVersion`、`RecoveryBoundary`、`externalTools`、HITL、典型场景与依赖清单）。

## Risks / Trade-offs

- **[Risk] SAA `2.1.0.1` `ReactAgent` 内部 `ToolInterceptor` 链、流式 API 与 `HumanInTheLoopHook` 的精确执行顺序可能与文档示例存在细节差异**（例如 `ToolInterceptor` 是否对每条工具调用串行或并行触发、`ModelInterceptor` 能否拦截流式 `Flux` 调用还是仅同步调用、`ReactAgent` 暴露的是 `stream()` 还是 `getAndCompileGraph().stream()`）→ **Mitigation**：`tasks.md` Task 1.2 要求执行模型先配置 `<optional>true</optional>` 依赖并用 `javap` 核对 `ReactAgent`、`ModelInterceptor`、`ToolInterceptor`、`HumanInTheLoopHook` 真实字节码，明确同步/流式拦截钩子后再落代码；若 `ModelInterceptor` 在 SAA 2.1.0.1 中仅拦截非流式路径，则同步在底层 `ChatModel` 包装层补充流式拦截以保证 `EventDelivery.DELTA` 与防重复计费不受影响。
- **[Risk] 同一批次中混合“已批准的本地工具 + Hands 外部工具”时，若直接逐个运行本地工具再挂起 Hands，崩溃后可能导致本地工具状态不一致** → **Mitigation**：统一策略——每批次先对全部本地 `SAFE`/普通工具的派发与结果逐个持久化进 `toolLedger`，或优先将同批所有外部 Hands 工具一次性提交 `Commit.tools` 并挂起，恢复后按 `toolLedger` 对已完成的本地工具直接重放结果，绝不重复执行。
- **[Risk] `SummarizationHook` 在恢复期触发额外摘要模型调用导致意外副作用或重复压缩** → **Mitigation**：因 `SummarizationHook` 的压缩结果写入 `OverAllState` 并随超步由 `DurableGraphCheckpointSaver.put(...)` 原子落盘，压缩完成后不会重复触发；测试中显式加入挂有 `SummarizationHook`（使用离线 Fake `ChatModel`）的重启恢复用例。
- **[Risk] 三层类加载隔离（仅 Spring AI / 仅 Graph Core / 全量 Agent Framework）回归破坏** → **Mitigation**：在 Task 4.2 编写专门的三层类加载隔离测试，分别在屏蔽 `com.alibaba.cloud.ai.*` 和仅屏蔽 `com.alibaba.cloud.ai.graph.agent.*` 的 `ClassLoader` 下验证 `ChatClient` 与 `StateGraph` 适配器无异常。
