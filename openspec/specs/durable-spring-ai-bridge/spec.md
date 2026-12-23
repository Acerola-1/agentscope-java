# durable-spring-ai-bridge Specification

## Purpose
Defines the shared bridge contracts between Spring AI 2.1 and AgentScope Durable inside the `agentscope-durable-adapter-harness-saa` module, covering dependency and classloading isolation, JSON/message/multimodal fidelity, Hands tool-result mapping, public/live event projection, and retryable failure classification.

## Requirements

### Requirement: Module isolation and optional SAA classloading boundary
The `agentscope-durable-adapter-harness-saa` module SHALL compile and run pure Spring AI `ChatClient` workloads without requiring any `com.alibaba.cloud.ai.*` artifacts on the runtime classpath, and SHALL resolve a single uniform Spring Framework 7.1.x version set inside the module without modifying the root repository's default Spring Boot 4.0.x / Spring 7.0.x dependency resolution for unrelated modules.

#### Scenario: Pure Spring AI classpath loads common bridge and ChatClient adapter
- **WHEN** an application includes `agentscope-durable-adapter-harness-saa` and Spring AI `2.1.0` dependencies without `spring-ai-alibaba-graph-core` or `spring-ai-alibaba-agent-framework` on the classpath
- **THEN** the shared bridge and `ChatClient` adapter initialize and execute turns without `NoClassDefFoundError` or `ClassNotFoundException`

#### Scenario: No mixed Spring Framework 7.0 and 7.1 versions in adapter module
- **WHEN** Maven resolves the dependency tree for `agentscope-durable-adapter-harness-saa`
- **THEN** all `org.springframework:*` artifacts resolve to a single consistent Spring 7.1.x minor line and existing `agentscope-durable` modules continue to build and pass tests without regression

#### Scenario: Distribution packaging excludes uber-jar shading
- **WHEN** distribution metadata is inspected
- **THEN** `agentscope-durable-adapter-harness-saa` is managed in `agentscope-bom` and is NOT included in `agentscope-all`

### Requirement: Lossless JSON bridging between Jackson 3 and Jackson 2
The bridge SHALL convert JSON payloads between Spring AI 2.1's Jackson 3 representation (`tools.jackson.*`) and Durable's Jackson 2 representation (`com.fasterxml.jackson.*`) without losing numeric portability, nested structures, or field values, and SHALL enforce Durable's portable-number constraints on checkpoint and tool payloads.

#### Scenario: Round-trip nested JSON with Jackson 3 and Jackson 2
- **WHEN** a complex JSON object containing nested objects, arrays, booleans, strings, nulls, and integers is bridged from Jackson 3 to Jackson 2 and back
- **THEN** the canonical JSON representation is identical and passes Durable JSON Schema validation

#### Scenario: Non-portable numbers are rejected before commit
- **WHEN** a tool argument or checkpoint value contains `NaN`, `Infinity`, or an out-of-range non-portable number
- **THEN** the bridge rejects the payload with `DurableException` (`INVALID`) before writing to `SessionBackend`

### Requirement: Multimodal message conversion and private MessagePart fidelity
The bridge SHALL convert `DurableMessages.Input` (`text`, `image`, `audio`, `video` with `url` or `base64` sources) into Spring AI `UserMessage` instances, project Spring AI `AssistantMessage` outputs into schema-valid public `DurableMessages.Message` objects (with configurable thinking exposure), and preserve ordered Spring AI 2.1 `MessagePart` entries (including `ReasoningPart`, `ToolCallPart`, `MediaPart`, and opaque provider payload metadata) inside private Durable checkpoints.

#### Scenario: Multimodal input round-trip to Spring AI UserMessage
- **WHEN** a Turn is submitted with `DurableMessages.Input` containing text plus a base64 image and a URL audio block
- **THEN** the bridge constructs a Spring AI `UserMessage` containing the corresponding text and media parts with preserved MIME types and sources

#### Scenario: Assistant output projection respects thinking policy while checkpoint retains opaque signatures
- **WHEN** a Spring AI model returns an `AssistantMessage` containing `TextPart`, `ReasoningPart` (with opaque provider signature metadata), and `ToolCallPart`
- **THEN** the private Durable checkpoint retains the complete ordered `MessagePart` list and opaque metadata across serialization/deserialization, while the public `message.completed` event includes `thinking` blocks only when thinking persistence is explicitly enabled and never leaks raw opaque provider signatures

### Requirement: Durable Hands ExecutionResult conversion to Spring AI ToolResponse
The bridge SHALL translate terminal Durable `ExecutionResult` payloads into Spring AI `ToolResponseMessage.ToolResponse` entries while preserving structured MCP (`mcp.result.v1`), batch (`durable.batch.v1`), JSON/text content, and terminal failure/cancellation/denial states.

#### Scenario: Succeeded structured Hands result
- **WHEN** a Hands executor returns `ExecutionState.SUCCEEDED` with an `mcp.result.v1` or JSON object payload
- **THEN** the bridge produces a `ToolResponse` matching the original `callId` and tool name containing the preserved structured content

#### Scenario: Failed, cancelled, or denied Hands result
- **WHEN** a Hands executor returns `ExecutionState.FAILED`, `CANCELLED`, or `DENIED`
- **THEN** the bridge produces a non-null `ToolResponse` reflecting the error, cancellation, or denial reason so the model can observe the truthful outcome without silently treating it as success

### Requirement: Protocol-compliant public and live event projection
The bridge SHALL emit public `EventInput` and best-effort `LiveEventInput` records conforming to `protocol/schema.json` and `EventProjection`, maintaining stable logical `messageId` identities across Runs and advancing `attempt` / `revision` monotonically on model retries or replays.

#### Scenario: Streaming preview followed by authoritative completion
- **WHEN** a model streams incremental text chunks and finishes a reasoning step
- **THEN** the bridge publishes `message.started` and `message.delta` live events with matching `messageId`, `attempt`, and `revision`, followed by a durable `message.completed` event in the same commit as the checkpoint update

#### Scenario: Retry after interrupted stream increments attempt
- **WHEN** a Run crashes mid-stream before committing a model response and a replacement host re-invokes the model for the same reasoning step
- **THEN** the replacement Run reuses the deterministic logical `messageId` and increments `attempt` so subscribing clients replace partial text rather than duplicating it

### Requirement: Retryable provider failure classification
The bridge SHALL classify transient model/HTTP failures (such as HTTP 429, 5xx, network I/O, and timeouts) as `DurableException(Code.UNAVAILABLE)` so `DurableRuntime` applies its configured `RecoveryPolicy`, while classifying invalid configuration, schema violations, and client 4xx errors (other than 408/429) as `DurableException(Code.INVALID)`.

#### Scenario: Transient rate limit triggers Durable retry policy
- **WHEN** a Spring AI `ChatModel` throws a transient HTTP 429 or socket timeout exception
- **THEN** the adapter surfaces `DurableException(Code.UNAVAILABLE)` without consuming local state corruption and allows `DurableRuntime` to retry according to the Turn's frozen `RecoveryPolicy`

#### Scenario: Non-retryable client error fails deterministically
- **WHEN** a Spring AI `ChatModel` throws an authentication or invalid-request (HTTP 400/401/403) error
- **THEN** the adapter surfaces `DurableException(Code.INVALID)` so `DurableRuntime` does not spin retries
