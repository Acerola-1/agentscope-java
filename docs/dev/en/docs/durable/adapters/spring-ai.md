---
title: "Spring AI ChatClient Adapter"
sidebarTitle: "Spring AI ChatClient"
description: "Connect Spring AI 2.1 ChatClient applications to DurableRuntime with Hands tool routing, HITL approvals, recovery, and checkpoint branching."
zh_link: /dev/zh/docs/durable/adapters/spring-ai
---

[`SpringAiChatClientAdapter`](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-durable/durable-adapters/durable-adapter-harness-saa/src/main/java/io/agentscope/durable/saa/chatclient/SpringAiChatClientAdapter.java) connects Spring AI `2.1.0` `ChatClient` applications to AgentScope Durable so they gain persistent Turn lifecycles across process restarts, Hands external tool routing, human-in-the-loop (HITL) approvals, local tool crash recovery, and backend-only checkpoint `restore`/`fork`.

> The `io.agentscope.durable.saa.common` and `io.agentscope.durable.saa.chatclient` packages depend strictly on pure Spring AI 2.1 and Durable Runtime, with zero `com.alibaba.cloud.ai.*` dependencies.

## Maven dependencies and Spring isolation

Add `agentscope-durable-adapter-harness-saa` alongside a durable backend such as `agentscope-extensions-durable-jdbc`.

<Warning>
Spring AI `2.1.0` targets Spring Boot `4.2.0`, Spring Framework `7.1.x`, and Jackson 3 (`tools.jackson.*`), whereas the main repository default starter stack stays on Spring Boot `4.0.x` / Spring Framework `7.0.x`. Import `spring-boot-dependencies:4.2.0` and `spring-ai-bom:2.1.0` locally in your host module's `<dependencyManagement>` and align `com.github.victools:jsonschema-*` to `5.0.0` so `org.springframework.*` versions never mix on the classpath.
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

JSON and portable-number interoperability between Spring AI 2.1 (Jackson 3) and Durable Runtime (Jackson 2) is handled transparently by [`DurableJacksonBridge`](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-durable/durable-adapters/durable-adapter-harness-saa/src/main/java/io/agentscope/durable/saa/common/DurableJacksonBridge.java), which rejects `NaN`/`Infinity` at boundaries.

## Connect via Factory-of-Builder

Pass a `Function<ChatClientBinding, ChatClient.Builder>` factory to `SpringAiChatClientAdapter.builder(...)`. On each Turn execution or takeover, the adapter calls this factory to assemble an isolated `ChatClient` while keeping your model, system instructions, tool callbacks, and compatible `CallAdvisor`/`StreamAdvisor` chains. Durable owns the persistent conversation checkpoint (`stateVersion="spring-ai-chatclient-v1"`).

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
                                    .defaultSystem("You are a reliable engineering assistant."))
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
        var turn = session.submit("req-1", "Summarize current progress.");
        var done = turn.await(Duration.ofSeconds(30)).toCompletableFuture().get();
        assert done.status() == TurnStatus.SUCCEEDED;
    }
}
```

The adapter declares `TOOL_BOUNDARY`, `DELTA`, and `externalTools=true`:
- Streaming deltas project onto public `message.started`, `message.delta`, `thinking.delta`, and `message.completed` events.
- `ThinkingPolicy(preview, save)` controls live thinking preview streaming and checkpoint retention independently.
- Native checkpoints preserve `MessagePart`, `ReasoningPart`, `ToolCallPart`, `MediaPart`, and `OpaquePayload` metadata losslessly.

## Hands external tool routing

For long-running operations or commands that belong in an isolated worker/sandbox (such as `DirectSandboxExecutor`), declare external routes with `.toolBindings(...)` or `.executors(Map.of(toolName, route))`:

```java
var sandboxTool =
        SandboxOperation.EXEC.bind(
                "sandbox.exec", "v1", "hands", "Run a command in the sandbox");

var adapter =
        SpringAiChatClientAdapter.builder(b -> ChatClient.builder(chatModel))
                .toolBindings(List.of(sandboxTool))
                .build();
```

Execution follows durable commit-before-side-effect semantics:
1. Before running any tool, the adapter atomically persists the model's `AssistantMessage` and checkpoint so crash recovery never replays the finished LLM step.
2. External tool calls commit their `ToolCall` dispatch and checkpoint together, transitioning the Turn to `TurnStatus.WAITING` and releasing the lease.
3. On completion, the recovering instance reconnects by the original `executionId`, maps `ExecutionResult` (`mcp.result.v1`, `durable.batch.v1`, JSON/text, `FAILED`/`CANCELLED`/`DENIED`) into a Spring AI `ToolResponseMessage` alongside `AppliedResult`, and resumes the next model round.
4. Tools routed via `executors(...)` without a valid JSON parameter schema fail fast with `DurableException(Code.INCOMPATIBLE)`.

See the offline two-process [Spring AI ChatClient example](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/durable/integrated/spring-ai-chatclient/README.en.md), plus [Long-running tools](/dev/en/docs/durable/core/async-tools) and [Tool and sandbox bindings](/dev/en/docs/durable/core/tool-bindings).

## Human-in-the-loop (HITL) approvals

Gate sensitive tool calls with `.confirmationRequired(...)` or Spring AI `@Tool` confirmation metadata:

```java
var adapter =
        SpringAiChatClientAdapter.builder(
                        b -> ChatClient.builder(chatModel).defaultToolCallbacks(refundTool))
                .confirmationRequired(call -> "issue_refund".equals(call.name()))
                .build();
```

When an approval-gated tool call is emitted:
1. The adapter persists the assistant message, emits `interaction.requested`, and parks at `WaitCondition("interaction:<id>", 0)`.
2. The host inspects `turn.pendingInteractions()` and calls `turn.respond(requestId, interactionId, true)` or `false` after authorization.
3. Approval proceeds to execute the tool; denial skips execution and injects a denial `ToolResponseMessage` so the model can report the outcome safely.

See [Approvals, external input and waits](/dev/en/docs/durable/core/interactions) for the full interaction contract.

## Local tool recovery policy (`LocalToolRecovery.Replay`)

For in-process local `ToolCallback` implementations, the adapter commits a `RUNNING` intent before invoking `callback.call(...)`:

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

| Policy | Intended for | Behavior after crash or lease takeover |
| --- | --- | --- |
| `LocalToolRecovery.Replay.SAFE` | Read-only or idempotent local callbacks | The replacement worker safely replays the interrupted callback |
| `LocalToolRecovery.Replay.NEVER` (default) | Non-idempotent or side-effecting local tools | Marks the interrupted call `UNKNOWN` and parks at `WaitCondition.NATIVE_TOOL_RECONCILIATION` until reconciled via `turn.signal(...)` |

See [Retries and reconciliation](/dev/en/docs/durable/core/retry) and [Interruptions and recovery](/dev/en/docs/durable/recovery).

## Checkpoints, restore, and fork

Register `ChatClientCheckpoints::restore` (backed by [`ChatClientCheckpointCodec`](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-durable/durable-adapters/durable-adapter-harness-saa/src/main/java/io/agentscope/durable/saa/chatclient/ChatClientCheckpointCodec.java)) on `DurableRuntime.Builder` to support `thread.restore(...)`, `thread.fork(...)`, and `thread.forkSession(...)`:

```java
var cps = thread.checkpoints(0, 20);
long targetPos = Long.parseLong(cps.get(0).position());

var branchedThread = thread.fork(targetPos, new ThreadKey(sessionKey, "branch-a"), "req-fork-1");
var branchedSession =
        thread.forkSession(targetPos, new SessionKey("demo", "session-branch"), "req-fork-2");
```

`ChatClientCheckpoints::restore` verifies snapshot metadata, checks version/namespace compatibility, rebinds `SessionKey`/`ThreadKey`, and writes the `Restoration` directly through `SessionBackend` without constructing a `ChatClient` or calling a model. Attempting to restore or fork an unsettled checkpoint (`!snapshot.settled()` or `turnState != null`) throws `DurableException(Code.CONFLICT)`. See [Checkpoints, restore and fork](/dev/en/docs/durable/core/checkpoints).

## Turn controls and common pitfalls

Before each reasoning/acting boundary and terminal commit, the adapter checks `verifyControl()`, `draining()`, and `pendingInputs()`, supporting [Turn queues and controls](/dev/en/docs/durable/core/turn-controls): `steer`, `inject`, `withdraw`, `pause` / `resume`, `cancel` (clearing unsettled `turnState` while preserving prior settled history), and stale-lease `FENCED` protection.

Watch out for these common pitfalls:

1. **Do not register external Memory or Session advisors**
   `ConflictingAdvisorDetector` fails fast with `DurableException(Code.INCOMPATIBLE)` if a builder carries `BaseChatMemoryAdvisor`, `MessageChatMemoryAdvisor`, `PromptChatMemoryAdvisor`, `SessionMemoryAdvisor`, `SessionTurnAdvisor`, or similar advisors. Side-channel memory stores diverge from the durable checkpoint on recovery and fork. Standard stateless `CallAdvisor`/`StreamAdvisor` chains remain supported.
2. **Never close over mutable per-Turn state outside the factory**
   Keep shared resources read-only or thread-safe and let the factory construct a fresh `ChatClient.Builder` per invocation.
3. **Preserve existing definitions when upgrading**
   Register new prompt or tool changes under a new definition version so in-flight or waiting Threads finish under their pinned definition. See [Host and version configuration](/dev/en/docs/durable/deploy/embedding).
