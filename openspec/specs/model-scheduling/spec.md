# model-scheduling Specification

## Purpose
Provides dedicated, JVM-configurable scheduling pools for model requests, blocking stream reads, and agent response event delivery so model concurrency is isolated from Reactor's shared global `boundedElastic` pool, together with caller-owned stream scheduler injection on HTTP transport builders.

## Requirements

### Requirement: Dedicated lazily initialized model scheduling pools
The system SHALL expose `ModelSchedulers.requests()`, `ModelSchedulers.streams()`, and `ModelSchedulers.responses()` as distinct, lazily initialized shared schedulers for model requests, stream reads, and agent response delivery. Workers SHALL be daemon threads with 60-second idle expiration and role prefixes, and callers MUST NOT dispose these shared schedulers.

#### Scenario: Shared pools are distinct and lazily bound to role-named daemon threads
- **WHEN** `ModelSchedulers.requests()`, `ModelSchedulers.streams()`, and `ModelSchedulers.responses()` are accessed and scheduled with tasks
- **THEN** all three calls return distinct non-null `Scheduler` instances whose worker threads use the prefixes `agentscope-model-request-`, `agentscope-model-stream-`, and `agentscope-model-response-`, respectively

### Requirement: Default capacity and JVM property customization
Each `ModelSchedulers` pool SHALL default to a maximum thread count of `max(64, 10 × Runtime.getRuntime().availableProcessors())` and a per-thread queued task capacity of `256`. Before a pool is first accessed, callers SHALL be able to override its limits via positive integer JVM system properties: `agentscope.model.requestThreadCap`, `agentscope.model.streamThreadCap`, `agentscope.model.responseThreadCap`, and `agentscope.model.taskQueueCapacity`.

#### Scenario: Custom JVM property overrides default capacity on low-vCPU hosts
- **WHEN** a JVM starts with `-XX:ActiveProcessorCount=2` and `-Dagentscope.model.requestThreadCap=4` before `ModelSchedulers.requests()` is first referenced, and 4 concurrent blocking tasks are scheduled on `ModelSchedulers.requests()`
- **THEN** all 4 tasks execute concurrently on `agentscope-model-request-*` threads without queueing behind one another

#### Scenario: Default cap exceeds 10x CPU floor on 2-vCPU hosts
- **WHEN** a JVM runs with 2 available processors and no `agentscope.model.*ThreadCap` override
- **THEN** each `ModelSchedulers` pool initializes with a thread cap of `64` rather than `20`

#### Scenario: Non-positive property value fails initialization
- **WHEN** `agentscope.model.requestThreadCap` (or any of the `agentscope.model.*` pool properties) is set to `0` or a negative integer before first pool access
- **THEN** initializing that pool fails with an `ExceptionInInitializerError` whose cause is an `IllegalArgumentException` stating that the property must be positive

### Requirement: Isolation of model execution, HTTP stream reads, and AgentBase event delivery from global boundedElastic
All blocking model calls (`OpenAIChatModel`, `DashScopeChatModel`, `OllamaChatModel`, `OpenAIResponsesChatModel`, `GeminiChatModel`, `AnthropicChatModel`), HTTP transport stream reads (`JdkHttpTransport`, `OkHttpTransport`), and `AgentBase.stream(...)` event delivery SHALL execute on `ModelSchedulers` pools (or caller-injected transport schedulers) rather than Reactor's global `Schedulers.boundedElastic()`.

#### Scenario: Model and agent paths progress while global boundedElastic is saturated
- **WHEN** `Schedulers.boundedElastic()` is configured with `-Dreactor.schedulers.defaultBoundedElasticSize=1` and its single worker is blocked by an application task
- **THEN** concurrent tasks on `ModelSchedulers.requests()`, SSE stream reads via `JdkHttpTransport` and `OkHttpTransport`, and `AgentBase.stream(...)` event delivery all complete without waiting on `Schedulers.boundedElastic()`

#### Scenario: Non-streaming OpenAIChatModel executes on model request scheduler
- **WHEN** `OpenAIChatModel` executes a non-streaming (`stream=false`) call
- **THEN** `HttpTransport.execute(...)` runs on an `agentscope-model-request-*` thread and never on a `boundedElastic-*` thread

#### Scenario: SDK model extensions route streaming and non-streaming work to matching pools
- **WHEN** `OpenAIResponsesChatModel` and `GeminiChatModel` execute in streaming vs non-streaming mode, and `AnthropicChatModel` reads SDK stream events
- **THEN** non-streaming calls subscribe on `ModelSchedulers.requests()` and blocking SDK stream reads subscribe on `ModelSchedulers.streams()` without redundant nested `subscribeOn` switches

### Requirement: Caller-owned streamScheduler injection on HTTP transport builders
Both `JdkHttpTransport.Builder` and `OkHttpTransport.Builder` SHALL provide a `streamScheduler(Scheduler)` method accepting a non-null caller-owned `Scheduler` for blocking stream reads, defaulting to `ModelSchedulers.streams()` when omitted. All existing public and package-private constructors on `JdkHttpTransport` and `OkHttpTransport` SHALL remain backward-compatible.

#### Scenario: Null streamScheduler is rejected eagerly
- **WHEN** `JdkHttpTransport.builder().streamScheduler(null)` or `OkHttpTransport.builder().streamScheduler(null)` is invoked
- **THEN** a `NullPointerException` is thrown immediately

#### Scenario: Custom streamScheduler runs stream reads and is never disposed by transport.close()
- **WHEN** a `JdkHttpTransport` or `OkHttpTransport` built with `.streamScheduler(customScheduler)` streams SSE chunks and `transport.close()` is subsequently called
- **THEN** chunks are emitted on `customScheduler`'s worker thread and `customScheduler.isDisposed()` remains `false`

### Requirement: Accurate 2.0.x documentation for model scheduling
Both the English and Chinese model building-block guides (`docs/v2/en/docs/building-blocks/model.md` and `docs/v2/zh/docs/building-blocks/model.md`) SHALL document `ModelSchedulers`, its four JVM system properties and defaults, and `JdkHttpTransport.builder().streamScheduler(...)` / `OkHttpTransport.builder().streamScheduler(...)` lifecycle ownership, without documenting unbackported `2.1.0` APIs such as `responseScheduler` or `responsePrefetch`.

#### Scenario: Documentation matches 2.0.x runtime behavior
- **WHEN** a user follows the `2.0.x` model scheduling documentation to configure `-Dagentscope.model.requestThreadCap` or `Builder.streamScheduler(Scheduler)`
- **THEN** every documented property name, default formula, and builder method exists and behaves as described in `2.0.x`
