# Tasks: `durable-saa-graph`

> **执行模型必读前置信息**
> - **阶段定位**：3 阶段串行计划中的 **第 2 阶段**。
> - **强制前置条件**：第 1 阶段 `durable-saa-chatclient` 必须已实现并通过验收（`agentscope-durable/durable-adapters/durable-adapter-harness-saa` 模块、`io.agentscope.durable.saa.common.*` 公共桥接层与 `SpringAiChatClientAdapter` 均已就绪）；后续第 3 阶段 `durable-saa-reactagent` 将直接复用本 Change 产出的 `io.agentscope.durable.saa.graph.*` 检查点与中断内核。
> - **参考代码**：复用 Change 1 的 `DurableJacksonBridge`、`SpringAiMessages`、`SpringAiToolResults`、`SpringAiMessageEvents`、`SpringAiToolEvents`、`DurableToolRouter`、`SpringAiErrorClassifier`；参考 `RemoteSubagentAdapter.java` 与 `AgentScopeCheckpoints.java`。
> - **硬约束**：`spring-ai-alibaba-graph-core` 必须声明 `<optional>true</optional>`；`io.agentscope.durable.saa.common` 与 `io.agentscope.durable.saa.chatclient` 严禁引入任何 `com.alibaba.cloud.ai.*` 依赖；Java 17 无 preview 特性；Spotless + Apache 2.0 License 头；零 Managed Agents 依赖；Maven 模块测试必须从仓库根目录加 `-T1C` 与 `-am`。

## 1. 引入 SAA Graph 可选依赖与字节码契约核实

- [ ] 1.1 在 `agentscope-durable/durable-adapters/durable-adapter-harness-saa/pom.xml` 的 `<dependencyManagement>` 中导入 `com.alibaba.cloud.ai:spring-ai-alibaba-bom:${spring-ai-alibaba.version}`（`2.1.0.1`），并新增 `<optional>true</optional>` 依赖 `com.alibaba.cloud.ai:spring-ai-alibaba-graph-core`；验证：`mvn -T1C -pl :agentscope-durable-adapter-harness-saa -am dependency:tree` 中所有 `org.springframework:*` 保持统一 Spring `7.1.x` 版本、零 `7.0.7` 混用，且现有 `SpringAiClasspathIsolationTest` 继续通过。
- [ ] 1.2 使用 `javap` 核对本地下载的 `spring-ai-alibaba-graph-core:2.1.0.1` 精确类签名（`StateGraph`、`CompiledGraph`、`CompileConfig`、`SaverConfig`、`RunnableConfig`、`OverAllState`、`NodeOutput`、`StreamingOutput`、`InterruptionMetadata`、`InterruptionMetadata.ToolFeedback`、`BaseCheckpointSaver`、`MemorySaver`、`Checkpoint`、`StateSerializer`、`SpringAIJacksonStateSerializer` 以及 `checkpoint-v1` 增量/外置元数据接口），确保本 Change 代码严格匹配实际字节码而非 1.x 旧接口；验证：模块 `mvn -T1C -pl :agentscope-durable-adapter-harness-saa -am test-compile` 通过。

## 2. Durable 托管的 Graph 检查点内核（`io.agentscope.durable.saa.graph`）

- [ ] 2.1 实现 `GraphCheckpoint`（`stateVersion="saa-graph-v1"`，含历史窗口裁剪与完整基线物化逻辑）与 `GraphStateBridge`（委托 `SpringAIJacksonStateSerializer` 或用户自定义 Jackson 3 `StateSerializer`，通过 Change 1 的 `DurableJacksonBridge` 桥接至 Jackson 2 `JsonNode` 并校验可移植数字），编写 `GraphStateBridgeTest` 覆盖 `OverAllState`（含 Spring AI `Message`/`MessagePart`、Map/List、自定义可序列化对象、不可序列化对象明确报 `INVALID` 与历史窗口裁剪后完整水合）；验证：`mvn -T1C -pl :agentscope-durable-adapter-harness-saa -am -Dtest=GraphStateBridgeTest test` 运行且全部通过。
- [ ] 2.2 实现 `DurableGraphCheckpointSaver`（实现 `BaseCheckpointSaver`，设计为包内可复用组件供 Change 3 `ReactAgent` 直接复用），包含：① 从 `HarnessContext.initialFrame().checkpoint()` 水合检查点栈；② 互斥锁保护并发并行分支的 `put(config, checkpoint)` 并在每次提交前校验租约与 `verifyControl()`/`draining()`；③ 原子提交 `GraphCheckpoint` + `StepChange`；④ `get`/`list`/`release` 语义（默认不清空已持久化的多轮 Thread 历史）；编写 `DurableGraphCheckpointSaverTest` 覆盖超步持久化、并行分支并发 `put` 序列化、租约丢失 `FENCED` 阻断以及多轮历史保留；验证：`mvn -T1C -pl :agentscope-durable-adapter-harness-saa -am -Dtest=DurableGraphCheckpointSaverTest test` 运行且全部通过。

## 3. `SaaGraphAdapter` 核心执行、流式预览与运行控制

- [ ] 3.1 实现 `GraphBinding`、`GraphInputMapper`、`GraphOutputMapper`、`GraphSteerHandler`、`GraphEventMapper` 与 `SaaGraphAdapter`（实现 `HarnessAdapter`，声明 `stateVersion="saa-graph-v1"`、`RecoveryBoundary.CHECKPOINT`、`EventDelivery.DELTA`，严格 Factory-of-Builder，检测并 fail-fast 拒绝 `CompileConfig`/`SaverConfig` 中已注册的外部 `BaseCheckpointSaver`）；编写 `SaaGraphAdapterBasicTest` 覆盖多节点顺序/条件路由/并行分支执行、节点崩机后从下一节点续跑（已提交节点不重跑）、跨 Turn 保留 `OverAllState`、并发 Session 隔离、`StreamingOutput` → `message.started`/`message.delta`/`thinking.delta`/`message.completed` 投影、以及外部 `MemorySaver`/自定义 Saver 触发 `DurableException(Code.INVALID)`；验证：`mvn -T1C -pl :agentscope-durable-adapter-harness-saa -am -Dtest=SaaGraphAdapterBasicTest test` 运行且全部通过。
- [ ] 3.2 实现 `GraphInterruptionBridge`（可复用组件，供 Change 3 复用）并在 `SaaGraphAdapter` 接入完整 HITL 中断闭环（静态 `interruptBefore`/`interruptAfter`、动态中断与 `InterruptionMetadata.ToolFeedback` 批处理 → `interaction.requested` + `WaitCondition("interaction:<id>", 0)` → `turn.respond(boolean / JSON)` 重建反馈并经 `RunnableConfig.HUMAN_FEEDBACK_METADATA_KEY` 恢复续跑 + `interaction.resolved`）；编写 `SaaGraphInterruptionTest` 覆盖静态节点中断跨重启恢复、多条混合审批/改参/拒绝 `ToolFeedback` 恢复以及重复回复幂等；验证：`mvn -T1C -pl :agentscope-durable-adapter-harness-saa -am -Dtest=SaaGraphInterruptionTest test` 运行且全部通过。
- [ ] 3.3 实现 Graph 级 Turn 控制、可选 Hands 节点工具桥接（`DurableGraphToolSupport`）与 `settle(FAILED/CANCELLED)` 结算：覆盖超步边界 `PAUSING`→`PAUSED` 与 `resume`、`draining()` 让出、`steer`/`inject` 经 `GraphSteerHandler` 消费、`cancel` 清空未决中断且保留先前已结清状态，以及配置 `.executors(...)`/`.toolBindings(...)` 时开启 `externalTools=true` 并支持节点内 Hands 工具挂起与 `AppliedResult` 恢复；编写 `SaaGraphControlsAndToolsTest` 覆盖全部控制指令与 Hands 工具节点故障恢复；验证：`mvn -T1C -pl :agentscope-durable-adapter-harness-saa -am -Dtest=SaaGraphControlsAndToolsTest test` 运行且全部通过。

## 4. Backend-only `restore`/`fork`（`NativeCheckpointCodec`）

- [ ] 4.1 实现 `GraphCheckpointCodec`（实现 `NativeCheckpointCodec`，`harnessType()="saa-graph"`，可被 Change 3 复用）与 `GraphCheckpoints`（兼容 `DurableRuntime.Builder.checkpoints(...)`，校验 `snapshot.settled()` 与 `turnState == null`，重绑定目标 `SessionKey`/`ThreadKey` 与 SAA `threadId` 后原子 `backend.restore(...)`，不构造或编译 `StateGraph`），编写 `GraphCheckpointsTest` 覆盖 `thread.restore()`、`thread.fork()`、`thread.forkSession()` 以及拒绝未结清/处于中断状态的检查点（`CONFLICT`）；验证：`mvn -T1C -pl :agentscope-durable-adapter-harness-saa -am -Dtest=GraphCheckpointsTest test` 运行且全部通过。

## 5. 离线 Example 与中英文文档

- [ ] 5.1 新增离线可运行示例 `agentscope-examples/durable/integrated/saa-graph/`（纳入 `agentscope-examples/durable/integrated/pom.xml`，自身 POM 覆盖 `<spring.boot.version>4.2.0</spring.boot.version>` 并引入 `spring-ai-alibaba-graph-core:2.1.0.1`，包含 `README.md`、`README.en.md`、`run.sh`），演示多节点图 + `interruptBefore` 人工审批中断 + 进程退出后由第二个 JVM 提交 `turn.respond(...)` 并续跑完成原 Turn（零 API Key、已执行节点计数严格为 1）；验证：执行 `bash agentscope-examples/durable/integrated/saa-graph/run.sh` 成功退出并输出预期节点计数与恢复结果。
- [ ] 5.2 在 `docs/dev/zh/docs/durable/adapters/spring-ai.md` 与 `docs/dev/en/docs/durable/adapters/spring-ai.md` 中新增 SAA `StateGraph` / `CompiledGraph` 完整章节（覆盖可选依赖、Factory-of-Builder、禁止外部 Saver 约束、`OverAllState` 序列化规则、HITL 中断审批、`steer`/`pause`、可选 Hands 节点、`restore`/`fork` 与恢复边界说明），并同步更新 `docs/dev/{zh,en}/docs/durable/examples/catalog.md`；验证：`cd docs && npm test && npm run validate && npm run broken-links` 全部通过。

## 6. 跨组件与进程级集成验收

- [ ] 6.1 编写双 JVM 进程重启恢复集成测试 `SaaGraphProcessRecoveryTest`（基于 SQLite，场景覆盖：① 多节点图超步间杀进程续跑且已完成节点不重跑；② `interruptBefore` 挂起后退出 JVM 1、JVM 2 审批续跑完成；③ 配置 Hands 工具节点后杀进程并续接原 `executionId`；④ 验证 `DurableAguiEventAdapter`/`ClaudeEventAdapter` 对图事件流的投影兼容）；验证：`mvn -T1C -pl :agentscope-durable-adapter-harness-saa -am -Dtest=SaaGraphProcessRecoveryTest test` 运行且全部通过。
- [ ] 6.2 执行全链路回归验收（含纯 Spring AI 类加载隔离回归测试，确保引入 `spring-ai-alibaba-graph-core` 后不破坏无 SAA 类路径的 `ChatClient`）；验证：`mvn -T1C -pl :agentscope-durable-adapter-harness-saa,:agentscope-durable-runtime,:agentscope-durable-example-saa-graph -am spotless:check test` 通过（并在交付报告中如实记录 Docker/MQ 与真实 Key 联调的独立可选状态）。

## Workflow follow-up

- 本 Change 完成后，作为第 3 阶段 `durable-saa-reactagent` 的前置检查点与中断内核。
- 评审确认通过后，按 OpenSpec 流程执行 `openspec archive durable-saa-graph`。
