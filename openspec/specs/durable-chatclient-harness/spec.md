# durable-chatclient-harness Specification

## Purpose
Defines the externally observable behavior of `SpringAiChatClientAdapter`, integrating Spring AI 2.1 `ChatClient` with AgentScope Durable as a `TOOL_BOUNDARY` `HarnessAdapter` supporting multi-turn checkpointing, streaming deltas, Hands external tools, local tool recovery, HITL confirmation, Turn controls, and backend-only `restore`/`fork`.

## Requirements

### Requirement: Capabilities and strict Factory-of-Builder registration
`SpringAiChatClientAdapter` SHALL implement `HarnessAdapter`, declare `stateVersion = "spring-ai-chatclient-v1"`, `RecoveryBoundary.TOOL_BOUNDARY`, `EventDelivery.DELTA`, `externalTools = true`, and `inputContentTypes = ["text", "image", "audio", "video"]`, and accept a per-invocation factory producing a fresh `ChatClient.Builder` rather than sharing mutable per-session state across invocations.

#### Scenario: Concurrent sessions execute safely on one adapter instance
- **WHEN** a single `SpringAiChatClientAdapter` instance is registered in `DurableRuntime` and serves two Sessions concurrently
- **THEN** each invocation builds an isolated `ChatClient` bound to its own `HarnessContext`, with zero cross-session message, advisor, or tool state leakage

#### Scenario: Conflicting external memory or session advisor is rejected fail-fast
- **WHEN** the user factory attaches a Spring AI external memory or session advisor (such as `MessageChatMemoryAdvisor`, `PromptChatMemoryAdvisor`, `SessionMemoryAdvisor`, `SessionTurnAdvisor`, or any `BaseChatMemoryAdvisor`) to `ChatClient.Builder`
- **THEN** the adapter rejects the invocation immediately with `DurableException(Code.INVALID)` before invoking the model or committing state

### Requirement: Multi-turn conversation persistence and crash recovery
The adapter SHALL persist the complete conversation history and in-progress Turn state inside Durable's `Commit.checkpoint` (never relying on external memory stores), so subsequent Turns on the same Thread and takeover Runs after host crash or restart continue from the exact last committed boundary.

#### Scenario: Multi-turn context survives process restart
- **WHEN** Turn 1 completes on JVM 1 and JVM 1 exits, then JVM 2 opens the same `SessionBackend` and submits Turn 2 on the same Thread
- **THEN** Turn 2 receives the complete message history from Turn 1 and produces a context-aware answer without re-running Turn 1

#### Scenario: Already-committed model response is not re-billed after crash before tool completion
- **WHEN** a model step returns a tool call, the adapter commits the checkpoint and tool intent, and the Brain JVM crashes before the tool completes
- **THEN** the replacement Brain loads the committed checkpoint, applies the tool result, and advances directly to the next reasoning step without re-invoking the first LLM call

### Requirement: Brain–Hands external tool routing and result application
The adapter SHALL allow configuring selected tool names via `Map<String, String>` executor routes or frozen `ToolBinding` catalogs, dispatch matching tool calls as Durable `Commit.tools` without executing them locally, park the Turn in `WAITING`, and resume the same Turn once terminal `ExecutionResult`s are accepted by `SessionBackend`.

#### Scenario: Detached external tool outlives Brain JVM replacement
- **WHEN** a `ChatClient` model requests a tool routed to a Durable Hands / Sandbox executor and the Brain process is killed while the external tool is running
- **THEN** a replacement Brain reconnects to the original `executionId` (never re-starting the tool), commits `AppliedResult` with the updated checkpoint, feeds the `ToolResponseMessage` back to `ChatClient`, and completes the original Turn

#### Scenario: Unknown external tool binding or missing schema fails incompatibly
- **WHEN** a routed tool name has neither a `ToolBinding` schema nor a registered Spring AI `ToolCallback` definition on the `ChatClient.Builder`
- **THEN** the adapter throws `DurableException(Code.INCOMPATIBLE)` before invoking the model

### Requirement: Human-in-the-loop tool confirmation
The adapter SHALL intercept tools marked for human confirmation (via Spring AI tool confirmation metadata or adapter-configured confirmation rules), emit `interaction.requested` with `kind = "confirmation"`, park the Turn in `WAITING` with `WaitCondition("interaction:<id>", 0)`, and resume execution upon durable `turn.respond(requestId, interactionId, boolean)` across restarts.

#### Scenario: Approved tool executes after restart
- **WHEN** a tool requiring confirmation is requested, the Turn parks in `WAITING`, the process restarts, and the application submits `turn.respond(reqId, interactionId, true)`
- **THEN** the adapter consumes the confirmation signal, emits `interaction.resolved`, executes the approved tool (locally or via Hands), and completes the Turn

#### Scenario: Denied tool does not execute and informs the model
- **WHEN** the application submits `turn.respond(reqId, interactionId, false)` for a pending confirmation interaction
- **THEN** the adapter consumes the signal without invoking the underlying tool, injects a denied `ToolResponseMessage`, and lets the model produce a final response

### Requirement: Truthful local in-process tool recovery
For local in-process Spring AI `ToolCallback` tools not routed to Hands, the adapter SHALL commit dispatch intent before execution and enforce frozen per-tool replay policies (`SAFE` vs `NEVER`, defaulting to `NEVER`), ensuring interrupted non-idempotent local tools are never silently re-executed.

#### Scenario: Safe local tool replays after mid-execution crash
- **WHEN** a local tool configured with `Replay.SAFE` is interrupted by a Brain crash after dispatch commit and before result commit
- **THEN** the replacement Brain re-executes the tool using the frozen arguments, commits the result, and completes the Turn

#### Scenario: Non-safe local tool parks as UNKNOWN until reconciled
- **WHEN** a local tool with default policy `Replay.NEVER` is interrupted by a Brain crash after dispatch commit and before result commit
- **THEN** the replacement Brain marks the tool `UNKNOWN`, parks the Turn in `WAITING` on `WaitCondition.NATIVE_TOOL_RECONCILIATION`, and resumes only after explicit host reconciliation submits a verified terminal outcome

### Requirement: Turn controls, lease fencing, and terminal settlement
The adapter SHALL honor Durable Turn controls (`steer`, `inject`, `withdraw`, `pause`, `resume`, `cancel`), host `draining()`, and lease fencing at safe reasoning/tool boundaries, and SHALL clear in-progress Turn state during `settle(FAILED/CANCELLED)` while keeping settled conversation history intact.

#### Scenario: Steer or inject input is applied before Turn completion
- **WHEN** a user submits `turn.steer(...)` or `turn.inject(...)` while the Turn is running
- **THEN** the adapter checks `pendingInputs()` before completing the Turn, consumes the signal(s), appends the new user input to the conversation history, commits the checkpoint, and runs a follow-up reasoning step before committing `SUCCEEDED`

#### Scenario: Pause and resume preserve progress without losing work
- **WHEN** `turn.pause(...)` is requested while the Turn is active
- **THEN** the adapter commits the latest safe checkpoint with `TurnStatus.PAUSED`, stops advancing the Turn, and upon `turn.resume(reqId, observedRevision)` continues from that checkpoint without duplicating already-committed steps

#### Scenario: Cancellation settlement preserves prior settled history
- **WHEN** Turn 2 is cancelled after Turn 1 succeeded and `settle(CANCELLED)` executes
- **THEN** all unsettled Turn 2 pending tool/turn state is cleared, Turn 2 commits `CANCELLED`, and a subsequent Turn 3 on the same Thread still sees Turn 1's settled history

#### Scenario: Fenced stale host cannot corrupt state
- **WHEN** a host loses its lease epoch before committing a model or tool step
- **THEN** `HarnessContext.commit(...)` raises `DurableException(Code.FENCED)`, the invocation terminates immediately without launching further tool calls, and the new lease owner advances cleanly

### Requirement: Backend-only checkpoint restore and fork
The adapter module SHALL provide a stateless `NativeCheckpointCodec` (`ChatClientCheckpointCodec`) and restorer (`ChatClientCheckpoints`) compatible with `DurableRuntime.Builder.checkpoints(...)`, allowing `thread.restore()`, `thread.fork()`, and `thread.forkSession()` from settled checkpoints without instantiating a `ChatClient` or calling a model.

#### Scenario: Forking a settled ChatClient Thread into a new Session
- **WHEN** an application calls `thread.forkSession(settledPosition, targetSessionKey, requestId)` on a Thread whose checkpoint was produced by `SpringAiChatClientAdapter`
- **THEN** the target Session's main Thread starts with the exact cloned settled message history and no in-progress Turn state, and a new Turn submitted to the forked Session continues from that historical point without modifying the source Thread

#### Scenario: Unsettled checkpoint is rejected for restore or fork
- **WHEN** an application attempts to restore or fork from a checkpoint whose Turn was not settled or contains pending tool calls
- **THEN** the restorer rejects the operation with `DurableException(Code.CONFLICT)`
