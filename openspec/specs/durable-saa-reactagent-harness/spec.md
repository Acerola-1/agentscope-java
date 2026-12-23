# durable-saa-reactagent-harness Specification

## Purpose
Defines the externally observable behavior of `SaaReactAgentAdapter`, integrating Spring AI Alibaba 2.1 `ReactAgent` with AgentScope Durable as a `TOOL_BOUNDARY` `HarnessAdapter` featuring Durable-backed Graph checkpointing, Brain–Hands external tools, mixed HITL tool approval batches, truthful local tool recovery (`SAFE`/`NEVER`/`UNKNOWN`), model replay/control interception, Turn controls, and backend-only `restore`/`fork`.

## Requirements

### Requirement: Optional Agent Framework dependency and three-tier classpath isolation
`SaaReactAgentAdapter` SHALL live inside `agentscope-durable-adapter-harness-saa` with `spring-ai-alibaba-agent-framework` declared `<optional>true</optional>`, preserving classpath isolation for both pure `ChatClient` and Graph-only consumers.

#### Scenario: Three-tier classpath isolation remains intact
- **WHEN** `spring-ai-alibaba-agent-framework` is absent from the runtime classpath
- **THEN** both `SpringAiChatClientAdapter` (without Graph Core) and `SaaGraphAdapter` (with Graph Core only) load and execute without `NoClassDefFoundError`

### Requirement: Capabilities and strict Factory-of-Builder registration
`SaaReactAgentAdapter` SHALL declare `stateVersion = "saa-reactagent-v1"`, `RecoveryBoundary.TOOL_BOUNDARY`, `EventDelivery.DELTA`, `externalTools = true`, and `inputContentTypes = ["text", "image", "audio", "video"]`, accept a per-invocation factory returning a fresh `ReactAgent.Builder`, preserve non-conflicting user Hooks and Interceptors, and reject conflicting external persistence fail-fast.

#### Scenario: External CheckpointSaver or conflicting memory on ReactAgent.Builder is rejected fail-fast
- **WHEN** the user factory configures a `ReactAgent.Builder` with an external `BaseCheckpointSaver` (such as `MemorySaver`, `RedisSaver`, or `MysqlSaver`) or a conflicting external `SessionMemoryAdvisor`/`ChatMemory`
- **THEN** the adapter fails immediately with `DurableException(Code.INVALID)` before invoking the model or committing state

#### Scenario: Concurrent sessions execute safely on one ReactAgent adapter instance
- **WHEN** a single `SaaReactAgentAdapter` instance serves two Sessions concurrently
- **THEN** each invocation builds an isolated `ReactAgent` with its own invocation-scoped checkpoint saver and interceptors, with zero cross-session state leakage

### Requirement: Model boundary control, streaming preview, and committed response reuse
The adapter SHALL intercept every `ReactAgent` model invocation at the reasoning boundary to enforce lease fencing, `draining()`, `PAUSING`, and `cancellationRequested` before sending LLM requests, record durable `model.call.started`/`model.call.completed` events and `StepChange(REASONING)`, stream `LiveEvent` previews (`message.started`, `message.delta`, `thinking.delta`, `tool.arguments.delta`), and avoid re-invoking the LLM for an already-committed reasoning step after a crash.

#### Scenario: Pause or cancellation stops before starting the next LLM call
- **WHEN** `turn.pause(...)` or `turn.cancel(...)` arrives while a tool is finishing and before the next ReAct reasoning iteration starts
- **THEN** the model interceptor detects the control state before invoking the LLM, avoids billing an unnecessary model call, and acknowledges `PAUSED` or yields to cancellation settlement

#### Scenario: Crash after model response commit does not re-bill LLM
- **WHEN** a `ReactAgent` reasoning step commits its `AssistantMessage` (with tool calls) to Durable checkpoint and the Brain crashes before tool execution completes
- **THEN** the replacement Brain resumes from the committed checkpoint and advances into tool resolution without re-invoking that LLM step

### Requirement: Brain–Hands external tool dispatch and result application for ReactAgent
The adapter SHALL intercept `ReactAgent` tool calls matching configured executor routes (`Map<String, String>`) or frozen `ToolBinding` catalogs, automatically expose `ToolBinding` schemas to `ReactAgent`, atomically commit `Commit.tools` and park the Turn in `WAITING` without local execution, and apply terminal `ExecutionResult`s via `AppliedResult` on resume across host restarts.

#### Scenario: Long-running Hands tool outlives Brain JVM kill during ReactAgent loop
- **WHEN** a `ReactAgent` invokes a tool routed to a Durable Sandbox/Hands executor and the Brain JVM is killed while the tool runs
- **THEN** a replacement Brain reconnects to the original `executionId`, commits `AppliedResult` with the updated checkpoint, returns the converted `ToolCallResponse` into the `ReactAgent` loop, and finishes the original Turn with exactly one remote tool execution

#### Scenario: Routed tool missing both ToolBinding and ReactAgent callback fails incompatibly
- **WHEN** a routed tool name in `executors` has no registered `ToolBinding` schema and no matching `ToolCallback` on `ReactAgent.Builder`
- **THEN** the adapter throws `DurableException(Code.INCOMPATIBLE)` before starting inference

### Requirement: Mixed Human-in-the-Loop tool approval batches across restarts
The adapter SHALL bridge SAA `ReactAgent` tool confirmation rules and `HumanInTheLoopHook` interruptions (`InterruptionMetadata.ToolFeedback`) to Durable `interaction.requested` events and `WaitCondition("interaction:<id>", 0)`, supporting mixed per-call decisions (`APPROVED`, `EDITED` arguments, `REJECTED`) within the same tool batch across process restarts, even when the LLM provider omits or repeats tool-call IDs.

#### Scenario: Mixed approve, edit, and reject batch resumes faithfully after restart
- **WHEN** a `ReactAgent` model proposes three tools in one batch requiring approval, the process restarts while `WAITING`, and the application approves tool 1, edits arguments of tool 2, and rejects tool 3 via `turn.respond(...)`
- **THEN** the replacement Brain consumes all confirmation signals, emits `interaction.resolved`, executes tool 1 with original arguments, executes tool 2 with the edited arguments, injects a rejection response for tool 3 without running it, and completes the Turn

### Requirement: Truthful local in-process tool recovery policies
For local `ReactAgent` tools not routed to Hands, the adapter SHALL commit `RUNNING` dispatch intent with frozen arguments before invoking the underlying tool handler and enforce per-tool recovery policies (`Replay.SAFE` vs `Replay.NEVER`, defaulting to `NEVER`) after mid-tool crashes.

#### Scenario: Safe local tool replays after mid-tool crash
- **WHEN** a local `ReactAgent` tool configured as `Replay.SAFE` is interrupted after dispatch commit and before result commit
- **THEN** the replacement Brain re-executes the tool with its frozen arguments, commits the result, and continues the ReAct loop

#### Scenario: Non-safe local tool parks in UNKNOWN awaiting host reconciliation
- **WHEN** a local `ReactAgent` tool with default `Replay.NEVER` is interrupted after dispatch commit and before result commit
- **THEN** the replacement Brain records `UNKNOWN`, parks the Turn in `WAITING` on `WaitCondition.NATIVE_TOOL_RECONCILIATION`, and continues only after authorized external reconciliation delivers a verified terminal result

### Requirement: Turn controls, multi-turn history, and terminal settlement
The adapter SHALL apply `steer` and `inject` inputs into the `ReactAgent` conversation state before completing a Turn, respect `withdraw`, `pause`/`resume`, `draining()`, and `cancel`, and clear in-progress tool/interruption state during `settle(FAILED/CANCELLED)` while keeping settled multi-turn conversation history intact.

#### Scenario: Steer arriving mid-loop redirects the next reasoning step
- **WHEN** `turn.steer(...)` is submitted while a `ReactAgent` is executing a tool step
- **THEN** the adapter consumes the steer signal at the next reasoning boundary, appends it to the `ReactAgent` message state, and allows the model to incorporate the new constraint before committing `SUCCEEDED`

#### Scenario: Cancelled Turn settles cleanly without corrupting prior Turns
- **WHEN** Turn 2 is cancelled while waiting on a tool approval or Hands execution and settles via `settle(CANCELLED)`
- **THEN** Turn 2's unsettled tool/interruption state is cleared, Turn 2 commits `CANCELLED`, and Turn 3 continues cleanly with Turn 1's settled conversation history

### Requirement: Backend-only checkpoint restore and fork for SAA ReactAgent
The adapter module SHALL provide `ReactAgentCheckpointCodec` (implementing `NativeCheckpointCodec`) and `ReactAgentCheckpoints` (compatible with `DurableRuntime.Builder.checkpoints(...)`), allowing `thread.restore()`, `thread.fork()`, and `thread.forkSession()` from settled `saa-reactagent-v1` checkpoints without constructing `ReactAgent` or invoking a model.

#### Scenario: Forking a settled ReactAgent Thread into an independent Session
- **WHEN** an application calls `thread.forkSession(settledPosition, targetSessionKey, requestId)` on a settled `saa-reactagent-v1` checkpoint
- **THEN** the new Session's main Thread starts with the cloned settled `ReactAgent` conversation state and rebound Thread identity, and subsequent Turns explore an independent branch without affecting the source Session

#### Scenario: Unsettled or waiting ReactAgent checkpoint is rejected for restore or fork
- **WHEN** an application attempts to restore or fork from a checkpoint with pending external tools, `UNKNOWN` local tools, or pending HITL approvals
- **THEN** `ReactAgentCheckpoints` throws `DurableException(Code.CONFLICT)`
