# Tasks: `durable-saa-reactagent`

> **执行模型必读前置信息**
> - **阶段定位**：3 阶段串行计划中的 **第 3 阶段（收官阶段）**。
> - **强制前置条件**：第 1 阶段 `durable-saa-chatclient`（`io.agentscope.durable.saa.common.*`）与第 2 阶段 `durable-saa-graph`（`io.agentscope.durable.saa.graph.*` 中的 `DurableGraphCheckpointSaver`、`GraphCheckpoint`、`GraphStateBridge`、`GraphInterruptionBridge`、`GraphEventMapper`、`GraphCheckpointCodec`）必须均已实现并通过验收。
> - **参考代码**：复用 Change 1 与 Change 2 的公共层和 Graph 内核；参考 `AgentScopeAdapter.java`、`NativeToolRecovery.java`、`ProcessRecoveryTest.java` 与 `HarnessExternalToolProcessRecoveryTest.java`。
> - **硬约束**：`spring-ai-alibaba-agent-framework` 必须声明 `<optional>true</optional>`；保持三层类加载隔离（`common`/`chatclient` 零 `com.alibaba.cloud.ai.*`，`graph` 零 `com.alibaba.cloud.ai.graph.agent.*`）；Java 17 无 preview 特性；Spotless + Apache 2.0 License 头；零 Managed Agents 依赖；Maven 模块测试必须从仓库根目录加 `-T1C` 与 `-am`。

## 1. 引入 SAA Agent Framework 可选依赖与字节码契约核实

- [ ] 1.1 在 `agentscope-durable/durable-adapters/durable-adapter-harness-saa/pom.xml` 新增 `<optional>true</optional>` 依赖 `com.alibaba.cloud.ai:spring-ai-alibaba-agent-framework`（由已导入的 `spring-ai-alibaba-bom:2.1.0.1` 管理版本）；验证：`mvn -T1C -pl :agentscope-durable-adapter-harness-saa -am dependency:tree` 中所有 `org.springframework:*` 保持统一 Spring `7.1.x` 版本、零 `7.0.7` 混用，且 Change 1 与 Change 2 全量测试继续通过。
- [ ] 1.2 使用 `javap` 核对本地下载的 `spring-ai-alibaba-agent-framework:2.1.0.1` 精确类签名（`ReactAgent`、`ReactAgent.Builder`、流式与同步调用方法、`ModelInterceptor`、`ModelCallHandler`、`ToolInterceptor`、`ToolCallRequest`、`ToolCallResponse`、`ToolCallHandler`、`Hook`/`AgentHook`/`ModelHook`、`HumanInTheLoopHook`、`SummarizationHook` 以及工具审批/预算 API），明确 `ModelInterceptor` 对流式调用的覆盖情况（若仅拦截同步路径则按 `design.md` 风险缓解方案在 `ChatModel` 包装层补充流式拦截）；验证：`mvn -T1C -pl :agentscope-durable-adapter-harness-saa -am test-compile` 通过。

## 2. `ReactAgent` 检查点封装与模型边界拦截（`io.agentscope.durable.saa.reactagent`）

- [ ] 2.1 实现 `ReactAgentBinding`、`ReactAgentCheckpoint`（`stateVersion="saa-reactagent-v1"`，组合 Change 2 的 `GraphCheckpoint` 并扩展 `committedModelSteps`、`toolLedger` 与规范化 `callId` 映射）以及外部冲突检测器（检测并 fail-fast 拒绝 `ReactAgent.Builder` 已配置的外部 `BaseCheckpointSaver` 或冲突 `SessionMemoryAdvisor`/`ChatMemory`）；编写 `ReactAgentCheckpointAndGuardTest` 覆盖冲突拒绝（`DurableException(Code.INVALID)`）及序列化/反序列化往返；验证：`mvn -T1C -pl :agentscope-durable-adapter-harness-saa -am -Dtest=ReactAgentCheckpointAndGuardTest test` 运行且全部通过。
- [ ] 2.2 实现 `ReactAgentDurableModelInterceptor`（及必要的流式 `ChatModel` 包装以保证 `EventDelivery.DELTA`）与 `SaaReactAgentAdapter` 推理主骨架（声明 `TOOL_BOUNDARY`、`DELTA`、`externalTools=true`，严格 Factory-of-Builder，复用 Change 2 的 `DurableGraphCheckpointSaver` 注入 `.saver(...)`）：实现调用前租约/`draining()`/`PAUSING`/`cancel` 检查、幂等键注入、`model.call.started`/`model.call.completed` + `TokenUsage` 记录、已提交模型回复本地重放（防崩溃后重复向 LLM 计费）、流式 `message.started`/`message.delta`/`thinking.delta`/`tool.arguments.delta` 推送以及保留用户非冲突 Hooks（含 `SummarizationHook`）；编写 `SaaReactAgentModelAndStreamTest` 覆盖并发隔离、多轮上下文、`SummarizationHook` 恢复、崩溃后已提交模型步不重复调用以及 `pause`/`cancel` 阻断下一次 LLM 请求；验证：`mvn -T1C -pl :agentscope-durable-adapter-harness-saa -am -Dtest=SaaReactAgentModelAndStreamTest test` 运行且全部通过。

## 3. 工具边界拦截、Hands 外部执行、混合审批与本地工具真实恢复

- [ ] 3.1 实现 `ReactAgentDurableToolInterceptor` 的 Brain–Hands 外部工具路径（支持 `Map<String, String> executors` 与冻结 `ToolBinding` 目录自动注册 schema，缺失 schema 抛 `INCOMPATIBLE`）：对同批全部未派发的 Hands 外部工具一次性原子提交 `ReactAgentCheckpoint` + `Commit.tools` + `TurnStatus.WAITING`，恢复时从 `Frame.tools()` 匹配终态 `ExecutionResult`、提交 `AppliedResult` 并直接返回 `ToolCallResponse`；编写 `SaaReactAgentHandsToolsTest` 覆盖单工具与多工具并行批派发、Brain 崩机重连原 `executionId`、结果应用后不重跑工具以及 `FAILED`/`CANCELLED`/`DENIED` 外部结果回传；验证：`mvn -T1C -pl :agentscope-durable-adapter-harness-saa -am -Dtest=SaaReactAgentHandsToolsTest test` 运行且全部通过。
- [ ] 3.2 接入 `HumanInTheLoopHook` / 声明式审批与 Change 2 `GraphInterruptionBridge` 协同：支持同批多工具混合 `APPROVED` / `EDITED`（改写参数并冻结进 `toolLedger` 与 Hands `ToolCall.arguments`） / `REJECTED` 决策、Provider 缺失或重复 `toolCallId` 时的确定性索引映射，以及跨重启 `turn.respond(...)` 续跑；编写 `SaaReactAgentHitlTest` 覆盖混合审批批处理、无/重复 `toolCallId` 场景及审批改参后路由到 Hands 执行的端到端测试；验证：`mvn -T1C -pl :agentscope-durable-adapter-harness-saa -am -Dtest=SaaReactAgentHitlTest test` 运行且全部通过。
- [ ] 3.3 实现本地进程内工具真实恢复与全量 Turn 控制/结算：本地工具执行前提交 `RUNNING` 意图与冻结参数/策略（`SAFE`/`NEVER`，默认 `NEVER`），崩机后 `SAFE` 重放、`NEVER` 标 `UNKNOWN` 并停在 `WaitCondition.NATIVE_TOOL_RECONCILIATION` 等待外部核实对账信号，同批已完成本地工具直接从 `toolLedger` 重放结果不重复执行；在推理与超步边界消费 `steer`/`inject` 并支持 `withdraw`/`pause`/`resume`/`cancel` 与 `settle(FAILED/CANCELLED)` 清理未决状态；编写 `SaaReactAgentLocalRecoveryAndControlsTest` 覆盖上述全部故障与控制场景；验证：`mvn -T1C -pl :agentscope-durable-adapter-harness-saa -am -Dtest=SaaReactAgentLocalRecoveryAndControlsTest test` 运行且全部通过。

## 4. Backend-only `restore`/`fork`（`NativeCheckpointCodec`）与三层类加载隔离验证

- [ ] 4.1 实现 `ReactAgentCheckpointCodec`（实现 `NativeCheckpointCodec`，`harnessType()="saa-reactagent"`，复用 `GraphCheckpointCodec` 并校验无未决工具/中断）与 `ReactAgentCheckpoints`（适配 `DurableRuntime.Builder.checkpoints(...)`，支持 `thread.restore()`、`thread.fork()`、`thread.forkSession()`，不构造 `ReactAgent`/LLM），编写 `ReactAgentCheckpointsTest` 覆盖已结清分支成功与未结清/等待工具/待审批检查点拒绝（`CONFLICT`）；验证：`mvn -T1C -pl :agentscope-durable-adapter-harness-saa -am -Dtest=ReactAgentCheckpointsTest test` 运行且全部通过。
- [ ] 4.2 扩展 `SpringAiClasspathIsolationTest` 为三层类加载隔离回归测试（① 屏蔽全部 `com.alibaba.cloud.ai.*` 验证 `ChatClient`；② 仅屏蔽 `com.alibaba.cloud.ai.graph.agent.*` 验证 `StateGraph`；③ 全量类路径验证 `ReactAgent`）；验证：`mvn -T1C -pl :agentscope-durable-adapter-harness-saa -am -Dtest=SpringAiClasspathIsolationTest test` 运行且全部通过。

## 5. 离线 Example 与三形态完整中英文文档

- [ ] 5.1 新增离线可运行示例 `agentscope-examples/durable/integrated/saa-reactagent/`（注册到 `agentscope-examples/durable/integrated/pom.xml`，自身 POM 覆盖 `<spring.boot.version>4.2.0</spring.boot.version>` 并引入 `spring-ai-alibaba-agent-framework:2.1.0.1`，包含 `README.md`、`README.en.md`、`run.sh`），离线零 Key 演示“ReAct 推理 → 混合工具审批 → Hands 沙箱工具执行中途杀进程 → 第二 JVM 接管续跑并完成原 Turn（受控文件副作用仅生效一次）”；验证：执行 `bash agentscope-examples/durable/integrated/saa-reactagent/run.sh` 成功退出并打印预期结果。
- [ ] 5.2 完善 `docs/dev/zh/docs/durable/adapters/spring-ai.md` 与 `docs/dev/en/docs/durable/adapters/spring-ai.md`，补全 SAA `ReactAgent` 章节以及 **ChatClient / SAA Graph / SAA ReactAgent 三形态选型与能力矩阵表**，更新 `docs/dev/{zh,en}/docs/durable/examples/catalog.md` 与 `agentscope-durable/README.md`；验证：`cd docs && npm test && npm run validate && npm run broken-links` 全部通过。

## 6. 跨组件、进程级集成验收与全量回归

- [ ] 6.1 编写双 JVM 进程重启恢复集成测试 `SaaReactAgentProcessRecoveryTest`（基于 SQLite + `DirectSandboxExecutor`，验证：① Hands 长工具执行中强杀 Brain JVM 后新 JVM 续接原 `executionId` 且受控副作用仅发生一次、已提交 LLM 步骤不重复调用；② 混合审批挂起跨进程重启恢复；③ 本地 `NEVER` 工具崩机标 `UNKNOWN` 并经外部对账信号续跑；④ 输出事件流兼容 `DurableAguiEventAdapter` 与 `ClaudeEventAdapter`）；验证：`mvn -T1C -pl :agentscope-durable-adapter-harness-saa -am -Dtest=SaaReactAgentProcessRecoveryTest test` 运行且全部通过。
- [ ] 6.2 执行全部三形态与 Durable 关联模块的全量编译、测试、Spotless 与独立性检查；验证：`mvn -T1C -pl :agentscope-durable-adapter-harness-saa,:agentscope-durable-runtime,:agentscope-durable-worker,:agentscope-durable-adapter-harness-agentscope,:agentscope-durable-adapter-agui,:agentscope-durable-adapter-claude,:agentscope-durable-example-spring-ai-chatclient,:agentscope-durable-example-saa-graph,:agentscope-durable-example-saa-reactagent -am spotless:check test` 与 `bash .github/scripts/check-shade-and-bom-sync.sh` 全部通过，并按需在本地执行 `python3 agentscope-durable/scripts/verify-independent.py`（交付报告中如实记录 Docker/MQ 与真实 Key 联调的独立可选验收状态）。

## Workflow follow-up

- 三个 Change 全部完成后，可在仓库外 `~/agentscope-3/docs/` 沉淀三形态联调与广域故障矩阵（Docker PostgreSQL + RocketMQ + 真实 Provider Key）独立验收报告。
- 评审确认通过后，按 OpenSpec 流程执行 `openspec archive durable-saa-reactagent`。
