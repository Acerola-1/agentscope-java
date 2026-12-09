---
title: "Spring AI ChatClient 适配器"
sidebarTitle: "Spring AI ChatClient"
description: "通过 SpringAiChatClientAdapter 将 Spring AI 2.1 ChatClient 接入 DurableRuntime，支持工具路由、HITL 审批、崩溃恢复与检查点分支。"
en_link: /dev/en/docs/durable/adapters/spring-ai
---

[`SpringAiChatClientAdapter`](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-durable/durable-adapters/durable-adapter-harness-saa/src/main/java/io/agentscope/durable/saa/chatclient/SpringAiChatClientAdapter.java) 将 Spring AI `2.1.0` 的 `ChatClient` 无缝接入 AgentScope Durable，让原生 Spring AI 应用获得跨进程持久化 Turn 生命周期、外部 Hands 工具路由、HITL 人工审批、本地工具恢复及检查点 `restore`/`fork` 能力。

> 该适配器包（`io.agentscope.durable.saa.common` 与 `io.agentscope.durable.saa.chatclient`）仅依赖纯 Spring AI 2.1 与 Durable Runtime，不依赖任何 `com.alibaba.cloud.ai.*` 组件。

## Maven 依赖与版本隔离

在接入模块中引入 `agentscope-durable-adapter-harness-saa` 与持久化后端（例如本地 SQLite 后端 `agentscope-extensions-durable-jdbc`）。

<Warning>
Spring AI `2.1.0` 基于 Spring Boot `4.2.0` 与 Spring Framework `7.1.x`（以及 Jackson 3 `tools.jackson.*`），而仓库默认 Spring Boot Starter 栈仍停留在 `4.0.x` / Spring Framework `7.0.x`。请在接入模块的 `<dependencyManagement>` 中局部导入 `spring-boot-dependencies:4.2.0`、`spring-ai-bom:2.1.0` 并将 `com.github.victools:jsonschema-*` 对齐到 `5.0.0`，避免不同主/次版本的 `org.springframework.*` 混用。
</Warning>

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>com.github.victools</groupId>
            <artifactId>jsonschema-generator</artifactId>
            <version>5.0.0</version>
        </dependency>
        <dependency>
            <groupId>com.github.victools</groupId>
            <artifactId>jsonschema-module-jackson</artifactId>
            <version>5.0.0</version>
        </dependency>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-dependencies</artifactId>
            <version>4.2.0</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-bom</artifactId>
            <version>2.1.0</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

<dependencies>
    <dependency>
        <groupId>io.agentscope</groupId>
        <artifactId>agentscope-durable-adapter-harness-saa</artifactId>
        <version>${agentscope.version}</version>
    </dependency>
    <dependency>
        <groupId>io.agentscope</groupId>
        <artifactId>agentscope-extensions-durable-jdbc</artifactId>
        <version>${agentscope.version}</version>
    </dependency>
</dependencies>
```

Spring AI 2.1（Jackson 3）与 Durable Runtime（Jackson 2）之间的所有 JSON 与可移植数字互操作均由 [`DurableJacksonBridge`](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-durable/durable-adapters/durable-adapter-harness-saa/src/main/java/io/agentscope/durable/saa/common/DurableJacksonBridge.java) 自动处理，并在边界处拒绝 `NaN`/`Infinity`。

## 使用 Factory-of-Builder 接入

向 `SpringAiChatClientAdapter.builder(...)` 传入 `Function<ChatClientBinding, ChatClient.Builder>` 工厂。每次 Turn 执行与接管恢复时，适配器都会调用该工厂创建隔离的 `ChatClient` 实例，保留你的模型、系统提示词、默认工具和自定义无冲突 `CallAdvisor`/`StreamAdvisor`，同时通过 Durable 检查点（`stateVersion="spring-ai-chatclient-v1"`）管理对话历史和推理边界。

```java
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.saa.chatclient.ChatClientCheckpoints;
import io.agentscope.durable.saa.chatclient.SpringAiChatClientAdapter;
import io.agentscope.durable.saa.common.ThinkingPolicy;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;

static void runWithSpringAi(Path dbDir, ChatModel chatModel) throws Exception {
    var adapter =
            SpringAiChatClientAdapter.builder(
                            binding -> ChatClient.builder(chatModel)
                                    .defaultSystem("你是一个可靠的工程助手。"))
                    .thinkingPolicy(new ThinkingPolicy(true, true))
                    .build();

    try (var backend = LocalBackend.open(dbDir);
            var runtime =
                    DurableRuntime.builder()
                            .backend(backend)
                            .harness(SpringAiChatClientAdapter.HARNESS, "1.0", adapter)
                            .checkpoints(
                                    SpringAiChatClientAdapter.HARNESS,
                                    ChatClientCheckpoints::restore)
                            .build()) {
        runtime.start();
        var session =
                runtime.createSession(
                        new SessionKey("demo", "ticket-101"),
                        SpringAiChatClientAdapter.HARNESS);
        var turn = session.submit("req-1", "总结当前进度。");
        var done = turn.await(Duration.ofSeconds(30)).toCompletableFuture().get();
        assert done.status() == TurnStatus.SUCCEEDED;
    }
}
```

适配器默认开启流式预览（`Capabilities` 声明 `TOOL_BOUNDARY`、`DELTA`、`externalTools=true`）：
- 流式片段会映射为规范化的 `message.started`、`message.delta`、`thinking.delta`、`message.completed` 事件；
- `ThinkingPolicy(preview, save)` 可独立控制是否向订阅端推送实时思考片段以及是否持久化推理摘要/签名；
- 私有检查点无损保留 `MessagePart`、`ReasoningPart`、`ToolCallPart`、`MediaPart` 及结构化 `OpaquePayload`。

## Hands 外部工具路由

当工具耗时较长或必须运行在独立 Worker / 沙箱环境中（如 `DirectSandboxExecutor`）时，通过 `.toolBindings(...)` 或 `.executors(Map.of(toolName, route))` 将该工具路由给 Durable `Executor`（即 Hands 侧）：

```java
var sandboxTool =
        SandboxOperation.EXEC.bind(
                "sandbox.exec", "v1", "hands", "Run a command in the sandbox");

var adapter =
        SpringAiChatClientAdapter.builder(b -> ChatClient.builder(chatModel))
                .toolBindings(List.of(sandboxTool))
                .build();
```

执行顺序保证故障恢复的幂等性与历史一致性：
1. 模型返回工具调用后，适配器在执行任何工具之前先原子提交模型回复与检查点（崩溃恢复不会重复调用上一轮 LLM）；
2. 对于路由至 Hands 的工具，Brain 在同一事务中持久化待执行的 `ToolCall` 与检查点，随后让出租约并将 Turn 置为 `TurnStatus.WAITING`；
3. 原宿主或接管实例重启后重连原 `executionId`，将结果（兼容 `mcp.result.v1`、`durable.batch.v1`、文本/JSON 与 `FAILED`/`CANCELLED`/`DENIED`）作为 `ToolResponseMessage` 与 `AppliedResult` 应用回对话历史并继续下一轮推理；
4. 若通过 `executors(...)` 路由的工具缺少合法 JSON 参数 Schema，适配器会快速失败并抛出 `DurableException(Code.INCOMPATIBLE)`。

离线可运行的双 JVM 沙箱恢复示例见 [Spring AI ChatClient 双进程示例](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/durable/integrated/spring-ai-chatclient/README.md)，更多关于异步工具与外部执行器的语义见 [长耗时异步工具](/dev/zh/docs/durable/core/async-tools) 与 [工具绑定与沙箱](/dev/zh/docs/durable/core/tool-bindings)。

## HITL 人工审批

需要审批后再执行的敏感操作，可通过 `.confirmationRequired(...)` 或 `@Tool` 确认规则拦截工具调用：

```java
var adapter =
        SpringAiChatClientAdapter.builder(
                        b -> ChatClient.builder(chatModel).defaultToolCallbacks(refundTool))
                .confirmationRequired(call -> "issue_refund".equals(call.name()))
                .build();
```

触发需要审批的工具时：
1. 适配器持久化 `AssistantMessage` 并发出 `interaction.requested` 事件，Turn 停在 `WaitCondition("interaction:<id>", 0)` 等待人工决议；
2. 业务端通过 `turn.pendingInteractions()` 查询待审批请求并授权调用 `turn.respond(requestId, interactionId, true)` 或 `false`；
3. **批准**后继续执行真实工具；**拒绝**后不执行真实副作用，而是向模型历史注入拒绝响应结果，让模型向用户说明原因并结束当前 Turn。

详细交互模型见 [审批、外部输入与等待](/dev/zh/docs/durable/core/interactions)。

## 本地工具恢复策略（`LocalToolRecovery.Replay`）

对于直接在 Brain 同进程执行的本地 `ToolCallback`，适配器在调用实际回调前会先向后端提交 `RUNNING` 意图并冻结本轮恢复点，避免中断导致盲目重放有副作用的操作：

```java
var adapter =
        SpringAiChatClientAdapter.builder(
                        b -> ChatClient.builder(chatModel).defaultToolCallbacks(queryTool, chargeTool))
                .localToolRecovery(
                        Map.of(
                                "query_order", LocalToolRecovery.Replay.SAFE,
                                "charge_card", LocalToolRecovery.Replay.NEVER))
                .build();
```

| 策略 | 适用场景 | 进程崩溃或租约抢占后的行为 |
| --- | --- | --- |
| `LocalToolRecovery.Replay.SAFE` | 纯只读或天然幂等本地工具 | 接管实例自动重新执行并完成该工具调用 |
| `LocalToolRecovery.Replay.NEVER`（默认） | 不可重放或副作用未知的本地操作 | 工具调用置为 `UNKNOWN`，Turn 停在 `WaitCondition.NATIVE_TOOL_RECONCILIATION`，等待宿主对账信号后再继续或结算 |

了解底层对账与重试契约，参阅 [重试与结果核实](/dev/zh/docs/durable/core/retry) 与 [中断场景与故障恢复](/dev/zh/docs/durable/recovery)。

## 检查点、恢复与分支（`restore` / `fork`）

在 `DurableRuntime.Builder` 上注册 `ChatClientCheckpoints::restore`（内部基于 [`ChatClientCheckpointCodec`](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-durable/durable-adapters/durable-adapter-harness-saa/src/main/java/io/agentscope/durable/saa/chatclient/ChatClientCheckpointCodec.java)），即可直接对已结清检查点执行 `thread.restore(...)`、`thread.fork(...)` 或 `thread.forkSession(...)`：

```java
var cps = thread.checkpoints(0, 20);
long targetPos = Long.parseLong(cps.get(0).position());

// 同一会话内分叉新 Thread，或跨 Session（同 namespace）分叉探索
var branchedThread = thread.fork(targetPos, new ThreadKey(sessionKey, "branch-a"), "req-fork-1");
var branchedSession =
        thread.forkSession(targetPos, new SessionKey("demo", "session-branch"), "req-fork-2");
```

`ChatClientCheckpoints::restore` 完全在后端存储层完成摘要校验、兼容版本检查与目标 `SessionKey`/`ThreadKey` 重绑定，**不构造 `ChatClient`、不调用模型**；如果传入未结清的检查点（`!snapshot.settled()` 或 `turnState != null`），会明确抛出 `DurableException(Code.CONFLICT)`。详细规则见 [检查点与分支](/dev/zh/docs/durable/core/checkpoints)。

## 运行控制与常见陷阱

适配器在安全边界与终态提交前统一检查 `verifyControl()`、`draining()` 与 `pendingInputs()`，完整支持 [任务队列与运行控制](/dev/zh/docs/durable/core/turn-controls)：`steer`、`inject`、`withdraw`、`pause` / `resume`、`cancel`（清空未结清 `turnState` 并保留历史已结清消息）以及过时租约的 `FENCED` 防护。

使用时的常见陷阱包括：

1. **严禁同时配置外部 Memory / Session Advisor**
   `ConflictingAdvisorDetector` 会在调用前快速失败并抛出 `DurableException(Code.INCOMPATIBLE)`，拒绝 `BaseChatMemoryAdvisor`、`MessageChatMemoryAdvisor`、`PromptChatMemoryAdvisor`、`SessionMemoryAdvisor`、`SessionTurnAdvisor` 等外部记忆增强器——因为它们会在恢复或分支时读写旁路存储，破坏检查点单一真相。请仅使用普通业务 `CallAdvisor` / `StreamAdvisor`。
2. **不要把有状态实例闭进适配器工厂外层**
   工厂会在每个 Turn  invocation 构造独立的 `ChatClient`；确保模型与配置可安全跨请求复用，会话相关状态通过 `DurableTurn` / 检查点流转。
3. **跨版本发布兼容旧检查点**
   修改 Prompt 或工具集合时使用新的定义版本注册新 Harness 定义，为尚未结清或审批中的旧 Thread 保留原 Harness 定义与对应 `ToolBinding`。[更多架构说明](/dev/zh/docs/durable/deploy/embedding)
