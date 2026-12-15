# Proposal

## Why

In `v2.0.5`, high-concurrency model workloads on low-vCPU containers (observed in production on 2 vCPU / 4 GB Kubernetes pods running 120–240 concurrent non-streaming `OpenAIChatModel` calls of 10–40s each) suffer severe pre-dispatch queueing delays (117.65s from span creation to outbound HTTP request) and timeout cascades. The root cause is that model classes and HTTP transports hardcode Reactor's global `Schedulers.boundedElastic()`, which defaults to `10 × availableProcessors` (20 threads on 2 vCPU); synchronous blocking HTTP/SDK calls saturate that shared pool in 20-request waves while `ModelUtils.applyTimeoutAndRetry()` counts queueing time against the request timeout budget.

Setting `-Dreactor.schedulers.defaultBoundedElasticSize=256` mitigates the immediate outage, but enlarges the JVM-global Reactor `boundedElastic` pool shared by application code, database/downstream clients, `ToolExecutor`, MCP, RAG, and state stores—creating risk of unintended concurrency spikes and cross-subsystem starvation. `main` (`2.1.0-SNAPSHOT`, PR #4154 / commit `a4306d63d`) introduced dedicated `ModelSchedulers` pools with `max(64, 10 × availableProcessors)` default thread caps and `agentscope.model.*` properties, so backporting a minimal, forward-compatible subset to `2.0.x` (`2.0.6-SNAPSHOT`) isolates model scheduling and provides model-scoped JVM tunability without pulling in `2.1.0`'s Durable/ReAct runtime refactor.

## What Changes

- Backport `io.agentscope.core.model.ModelSchedulers` (`requests()`, `streams()`, `responses()`) verbatim from `main` into `agentscope-core`, raising default thread caps from `10 × CPU` to `max(64, 10 × availableProcessors)` with per-thread queue capacity `256` and exposing JVM properties `agentscope.model.requestThreadCap`, `agentscope.model.streamThreadCap`, `agentscope.model.responseThreadCap`, and `agentscope.model.taskQueueCapacity`.
- Migrate all 12 model/transport `Schedulers.boundedElastic()` call sites (`OpenAIChatModel`, `DashScopeChatModel`, `OllamaChatModel`, `OpenAIResponsesChatModel`, `GeminiChatModel`, `AnthropicChatModel`, `JdkHttpTransport`, `OkHttpTransport`) and 1 `AgentBase.createEventStream()` `publishOn` call site off Reactor's global `boundedElastic` onto `ModelSchedulers`.
- Add caller-owned `Builder.streamScheduler(Scheduler)` overrides to `JdkHttpTransport` and `OkHttpTransport` matching `main`'s signature and lifecycle contract (never disposed by `transport.close()`), while keeping `2.0.x`'s existing streaming state machines (`sendInputStreamAsync`, `Flux.create`, timeout and cancellation logic) intact.
- Document `ModelSchedulers` properties and `streamScheduler(...)` usage in `docs/v2/en/docs/building-blocks/model.md` and `docs/v2/zh/docs/building-blocks/model.md`.
- Add unit and subprocess JVM isolation regression tests (`ModelSchedulersTest`, `HttpTransportStreamSchedulerTest`, `OpenAIChatModelSchedulingTest`).
- **Out of Scope**:
  - Adding `.requestScheduler(Scheduler)` to Model builders (not present on `main`; avoids `2.0.x`/`main` API divergence).
  - Backporting `main`'s `JdkHttpTransport`/`OkHttpTransport` streaming rewrites (`sendInputStream` sync-on-stream-worker, `Flux.using`, `responseScheduler`, `HttpTransportConfig.responsePrefetch`).
  - Adding `HttpTransport.executeAsync` or altering `ModelUtils.applyTimeoutAndRetry()` timeout start semantics or scheduler metrics.
  - Migrating non-model `Schedulers.boundedElastic()` usages (`ReActAgent` state persistence, `ToolExecutor`, MCP, RAG, state stores).

## Capabilities

### New Capabilities
- `model-scheduling`: Dedicated, lazily created, JVM-configurable thread pools (`ModelSchedulers`) isolating model requests, blocking stream reads, and agent response event delivery from Reactor's global `Schedulers.boundedElastic()`, plus caller-owned `streamScheduler` injection on `JdkHttpTransport` and `OkHttpTransport` builders.

### Modified Capabilities
<!-- No existing OpenSpec capability specs exist in openspec/specs/. -->

## Impact

- **Target branch / version**: `upstream/2.0.x` (`2.0.6-SNAPSHOT`), staged in worktree `/tmp/agentscope-java-2.0.x-model-schedulers` (branch `backport/2.0.x-model-schedulers`).
- **Modules modified**:
  - `agentscope-core` (`ModelSchedulers`, `JdkHttpTransport`, `OkHttpTransport`, `AgentBase`, tests)
  - `agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai` (`OpenAIChatModel`, test)
  - `agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-dashscope` (`DashScopeChatModel`)
  - `agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-ollama` (`OllamaChatModel`)
  - `agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai-official` (`OpenAIResponsesChatModel`)
  - `agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-gemini` (`GeminiChatModel`)
  - `agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-anthropic` (`AnthropicChatModel`)
  - `docs/v2/en/docs/building-blocks/model.md` and `docs/v2/zh/docs/building-blocks/model.md`
- **APIs & Compatibility**: Backward-compatible with `2.0.5` constructors and builders; forward-compatible subset of `main` (`2.1.0`), except `AnthropicChatModel` still uses `boundedElastic` on `main` (tracked as a follow-up gap).
- **Dependencies**: None added; uses existing Project Reactor `Scheduler` / `Schedulers` APIs.
