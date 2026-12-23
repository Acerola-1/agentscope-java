# durable-saa-graph-harness Specification

## Purpose
Defines the externally observable behavior of `SaaGraphAdapter`, integrating Spring AI Alibaba 2.1 `StateGraph` / `CompiledGraph` workflows into AgentScope Durable with Durable-owned superstep checkpoints, Human-in-the-Loop interruption/resume, streaming previews, Turn controls, optional Hands tool bridging, and backend-only `restore`/`fork`.

## Requirements

### Requirement: Optional SAA Graph dependency and classpath isolation
`SaaGraphAdapter` SHALL live inside `agentscope-durable-adapter-harness-saa` with `spring-ai-alibaba-graph-core` declared `<optional>true</optional>`, without introducing any `com.alibaba.cloud.ai.*` references into the shared Spring AI bridge or `ChatClient` packages.

#### Scenario: Pure ChatClient classpath remains unaffected
- **WHEN** `spring-ai-alibaba-graph-core` is absent from the runtime classpath
- **THEN** `SpringAiChatClientAdapter` and `io.agentscope.durable.saa.common` continue to load and pass all tests without classloading failures

### Requirement: Capabilities and strict Factory-of-Builder registration
`SaaGraphAdapter` SHALL declare `stateVersion = "saa-graph-v1"`, `RecoveryBoundary.CHECKPOINT`, `EventDelivery.DELTA`, `inputContentTypes = ["text", "image", "audio", "video"]`, and `externalTools = false` by default (`true` when external Hands tool support is configured), and SHALL accept a per-invocation factory returning a fresh `StateGraph` with fail-fast rejection of external savers.

#### Scenario: Existing external BaseCheckpointSaver is rejected fail-fast
- **WHEN** the user's `CompileConfig` or `SaverConfig` registers any external `BaseCheckpointSaver` (such as `MemorySaver`, `RedisSaver`, `MysqlSaver`, `PostgresSaver`, `MongoSaver`, or `FileSystemSaver`)
- **THEN** the adapter fails immediately with `DurableException(Code.INVALID)` before executing any graph node so `SessionBackend` remains the sole authoritative store

#### Scenario: Concurrent sessions execute safely on one graph adapter instance
- **WHEN** a single `SaaGraphAdapter` instance serves two Sessions concurrently
- **THEN** each invocation compiles an isolated `CompiledGraph` bound to its own `HarnessContext` and invocation-scoped checkpoint saver with zero cross-session state leakage

### Requirement: Superstep checkpoint persistence and node-boundary crash recovery
The adapter SHALL back SAA Graph's `BaseCheckpointSaver` exclusively with Durable's `HarnessContext`, committing each graph superstep checkpoint atomically with lease fencing and `StepChange` records so a replacement Brain resumes directly from the next unexecuted node without re-running already-committed nodes.

#### Scenario: Multi-node graph resumes from next node after mid-graph crash
- **WHEN** a 3-node graph (`nodeA -> nodeB -> nodeC`) commits checkpoints after `nodeA` and `nodeB`, and the Brain process crashes while executing `nodeC`
- **THEN** a replacement Brain hydrates the committed checkpoint stack from `SessionBackend`, does NOT re-execute `nodeA` or `nodeB`, executes `nodeC`, and completes the original Turn

#### Scenario: Fenced host cannot advance subsequent graph nodes
- **WHEN** a Brain host loses its lease epoch before `BaseCheckpointSaver.put(...)` commits a node transition
- **THEN** `HarnessContext.commit(...)` throws `DurableException(Code.FENCED)`, the graph stream terminates immediately, and no downstream node executes on the stale host

#### Scenario: Multi-turn stateful graph retains OverAllState across Turns
- **WHEN** Turn 1 finishes on JVM 1 and Turn 2 is submitted on the same Thread after restart on JVM 2
- **THEN** Turn 2 starts with the persisted `OverAllState` from Turn 1's settled checkpoint (including Spring AI `Message` / `MessagePart` histories and custom JSON-serializable state keys)

### Requirement: Human-in-the-loop InterruptionMetadata bridged to Durable WaitCondition
When a graph triggers static interruption (`interruptBefore` / `interruptAfter`) or dynamic interruption returning `InterruptionMetadata`, the adapter SHALL commit the graph checkpoint, emit `interaction.requested` public event(s), park the Turn in `WAITING` with a matching `WaitCondition("interaction:<id>", 0)`, and resume the graph from the exact interrupted node when the application submits durable `turn.respond(...)` feedback across restarts.

#### Scenario: Static node interruption resumes after restart via turn.respond
- **WHEN** a graph compiled with `interruptBefore("humanReview")` reaches `humanReview`, parks in `WAITING`, the process restarts, and the application answers `turn.pendingInteractions()` via `turn.respond(requestId, interactionId, payload)`
- **THEN** the replacement Brain injects the reconstructed feedback via `RunnableConfig.HUMAN_FEEDBACK_METADATA_KEY`, consumes the signal, emits `interaction.resolved`, executes `humanReview` and downstream nodes, and completes the Turn

#### Scenario: Mixed ToolFeedback interruption decisions are preserved faithfully
- **WHEN** an `InterruptionMetadata` carries multiple pending `ToolFeedback` entries and the application submits approval, edit, or rejection decisions
- **THEN** the adapter reconstructs the exact `InterruptionMetadata` feedback items in order and resumes the graph without losing or conflating tool call identities

### Requirement: Graph streaming previews and public output projection
The adapter SHALL consume `CompiledGraph.stream(...)`, map `StreamingOutput` chunks to best-effort `LiveEvent` previews (`message.started`, `message.delta`, `thinking.delta`) with deterministic per-node/per-superstep logical `messageId` identities, and commit authoritative `message.completed` and Turn `output` payloads via the configured output mapper.

#### Scenario: Streaming LLM node delivers live deltas and authoritative final message
- **WHEN** a graph containing a streaming LLM node executes
- **THEN** subscribers receive incremental `message.delta` live previews during node generation followed by a durable `message.completed` event and settled Turn `output` matching `EventProjection`

### Requirement: Turn controls, pause/resume, and terminal settlement for Graphs
The adapter SHALL check `draining()`, `PAUSING`, `cancellationRequested`, and `pendingInputs()` (`input:steer` / `input:inject`) at every superstep checkpoint boundary and before committing `SUCCEEDED`, and SHALL clear unsettled in-progress interruption/turn state during `settle(FAILED/CANCELLED)` while retaining settled thread state.

#### Scenario: Pause at superstep boundary and resume without replaying completed nodes
- **WHEN** `turn.pause(...)` is requested while `nodeA` is running in `nodeA -> nodeB`
- **THEN** the adapter commits `nodeA`'s checkpoint with `TurnStatus.PAUSED`, halts before `nodeB`, and upon `turn.resume(requestId, observedRevision)` resumes directly at `nodeB`

#### Scenario: Steer or inject input is consumed before Turn completion
- **WHEN** `turn.steer(...)` or `turn.inject(...)` arrives while a graph Turn is running
- **THEN** the adapter invokes its configured steer handler (or default `messages` state appender) to consume the signal before completing the Turn, preventing backend `CONFLICT` rejections

#### Scenario: Cancelled interrupted Turn settles cleanly for next Turn
- **WHEN** a Turn parked on a graph `InterruptionMetadata` is cancelled via `turn.cancel(...)`
- **THEN** `settle(CANCELLED)` clears the pending interruption metadata, preserves the prior settled thread checkpoint, commits `CANCELLED`, and allows subsequent Turns on the same Thread to run cleanly

### Requirement: Optional Hands external tool bridging inside Graph nodes
When configured with external tool routes or frozen `ToolBinding` catalogs, the adapter SHALL expose an invocation-scoped Durable tool bridge so graph tool/LLM nodes can dispatch routed tool calls to Durable Hands executors, park in `WAITING`, and apply terminal `ExecutionResult`s across host restarts.

#### Scenario: Graph node dispatches routed tool to Hands and resumes after restart
- **WHEN** a graph configured with a `ToolBinding` invokes a routed external tool inside a node and the Brain restarts while Hands runs the tool
- **THEN** the replacement Brain applies the accepted `ExecutionResult` with `AppliedResult` and resumes the graph without re-executing the external tool

### Requirement: Backend-only checkpoint restore and fork for SAA Graphs
The adapter module SHALL provide `GraphCheckpointCodec` (implementing `NativeCheckpointCodec`) and `GraphCheckpoints` (compatible with `DurableRuntime.Builder.checkpoints(...)`), enabling `thread.restore()`, `thread.fork()`, and `thread.forkSession()` from settled `saa-graph-v1` checkpoints without constructing or compiling the `StateGraph`.

#### Scenario: Forking a settled SAA Graph Thread to a new Thread or Session
- **WHEN** an application calls `thread.fork(...)` or `thread.forkSession(...)` at a settled graph checkpoint position
- **THEN** the destination Thread receives the cloned `GraphCheckpoint` with rebound Durable and SAA `threadId` metadata, zero pending interruption state, and can execute an independent branch without mutating the source Thread

#### Scenario: Restoring an unsettled or interrupted checkpoint is rejected
- **WHEN** an application attempts to restore or fork from a checkpoint whose Turn is unsettled or still holds a pending interruption
- **THEN** `GraphCheckpoints` rejects the request with `DurableException(Code.CONFLICT)`
