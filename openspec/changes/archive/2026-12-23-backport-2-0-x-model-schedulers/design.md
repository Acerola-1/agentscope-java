# Design

## Context

See `proposal.md` for incident motivation. On `upstream/2.0.x` (`2.0.6-SNAPSHOT`), Reactor's `Schedulers.boundedElastic()` was hardcoded across 12 call sites in model extensions and HTTP transports plus 1 call site in `AgentBase.createEventStream()`. On a 2 vCPU container, `boundedElastic()` caps worker threads at `10 × 2 = 20`. Because non-streaming model calls (`OpenAIChatModel`, `DashScopeChatModel`, `OllamaChatModel`, `OpenAIResponsesChatModel`, `GeminiChatModel`) execute blocking HTTP/SDK calls inside `Flux.defer(...).subscribeOn(Schedulers.boundedElastic())`, 120–240 concurrent calls serialize in 20-request waves while `ModelUtils.applyTimeoutAndRetry()` measures timeout from subscription time.

Meanwhile, `main` (`2.1.0-SNAPSHOT`, PR #4154 / commit `a4306d63d`) merged a large Durable/ReAct runtime refactor alongside `ModelSchedulers`, a streaming state-machine rewrite of `JdkHttpTransport` and `OkHttpTransport`, `responseScheduler`, and `HttpTransportConfig.responsePrefetch`.

## Goals / Non-Goals

**Goals:**
- Raise the default model concurrency floor from `10 × CPU` (`20` on 2 vCPU) to `max(64, 10 × CPU)`.
- Isolate model scheduling from Reactor's global `Schedulers.boundedElastic()` so operators can tune model threads independently via `-Dagentscope.model.*` without affecting application, DB, tool, MCP, RAG, or state-store workloads.
- Keep the `2.0.x` diff minimal, low-risk, and forward-compatible with `main` (`2.1.0`) at the public API surface (`AnthropicChatModel` scheduling parity on `main` is addressed in a companion `main` PR).

**Non-Goals:**
- Adding per-instance `.requestScheduler(Scheduler)` to Model builders (absent on `main`).
- Rewriting `JdkHttpTransport` (`sendInputStreamAsync`) or `OkHttpTransport` (`Flux.create`) streaming/timeout/cancellation internals.
- Changing `HttpTransport` SPI (`executeAsync`) or `ModelUtils.applyTimeoutAndRetry()` timeout accounting.

## Decisions

### Decision 1: Model-layer JVM isolation (`1A`) vs Model Builder `.requestScheduler(Scheduler)` (`1B`)
- **Choice**: Adopt `1A` — backport `ModelSchedulers` (`requests()`, `streams()`, `responses()`) and migrate model/transport/`AgentBase` call sites without adding new public Model Builder `.requestScheduler(Scheduler)` APIs.
- **Rationale**: The customer concern with `-Dreactor.schedulers.defaultBoundedElasticSize=256` is that it alters the JVM-global Reactor pool shared by non-model subsystems. `ModelSchedulers` creates model-only pools (`agentscope-model-*`), eliminating cross-subsystem blast radius while remaining a strict subset of `main` (`2.1.0`).
- **Alternative rejected**: Adding `Builder.requestScheduler(Scheduler)` to Model builders (`1B`). `main` does not yet have this API; adding it in `2.0.x` first would create an API fork and require a parallel `main` PR across five model modules, exceeding the minimal backport goal.

### Decision 2: Minimal transport scheduler wiring (`3A`) vs full `main` transport rewrite (`3B`)
- **Choice**: Adopt `3A` — preserve `2.0.x`'s `JdkHttpTransport.sendInputStreamAsync` and `OkHttpTransport.Flux.create` streaming implementations untouched, inject a `streamScheduler` field defaulting to `ModelSchedulers.streams()`, and expose `Builder.streamScheduler(Scheduler)` with identical signature and caller-owned lifecycle to `main`.
- **Rationale**: The DST production issue is non-streaming (`HttpTransport.execute()` scheduled on `ModelSchedulers.requests()`). Rewriting `JdkHttpTransport`/`OkHttpTransport` streaming cancellation, `sendInputStream`, `responseScheduler`, and `HttpTransportConfig.responsePrefetch` in a `2.0.x` patch release introduces unnecessary regression risk in SSE connection/cancellation handling.
- **Alternative rejected**: Backporting the full ~300-line transport streaming rewrite from PR #4154 (`3B`).

### Decision 3: `AgentBase.createEventStream()` migration (`3C`) vs model-only scope (`3D`)
- **Choice**: Adopt `3C` — replace the 1 `.publishOn(Schedulers.boundedElastic())` call in `AgentBase.createEventStream()` with `.publishOn(ModelSchedulers.responses())`.
- **Rationale**: A 1-line change that aligns `AgentBase` with `main`, prevents `agent.stream(...)` callers from queueing on global `boundedElastic`, and activates `ModelSchedulers.responses()` in `2.0.x` rather than leaving it unused.
- **Alternative rejected**: Leaving `AgentBase` on `boundedElastic` (`3D`).

### Decision 4: Provider-specific scheduler mapping and immutability
- **No mutable static setters on `ModelSchedulers`**: Keeping `Requests`, `Streams`, and `Responses` lazy inner holders avoids initialization races and global mutable state across tests.
- **`GeminiChatModel` cleanup**: On `2.0.x`, `GeminiChatModel` wrapped the outer `Flux.defer(...).subscribeOn(boundedElastic)` and also had an inner `Flux.fromIterable(responseStream).subscribeOn(boundedElastic)` for streaming. Consolidating onto outer `.subscribeOn(streamEnabled ? ModelSchedulers.streams() : ModelSchedulers.requests())` matches `main` and removes the redundant thread hop.
- **`AnthropicChatModel` parity**: On `2.0.x`, non-streaming uses `Mono.fromFuture(client.async().messages().create(params))` inside `Flux.defer`, while streaming invokes synchronous blocking `client.messages().createStreaming(params)` and iterates `streamResponse.stream()`. We removed the redundant inner `.subscribeOn(...)` on `Flux.fromStream(...)` and moved scheduling to the outer `responseFlux` (`streamEnabled ? ModelSchedulers.streams() : ModelSchedulers.requests()`) before `ModelUtils.applyTimeoutAndRetry(...)` so both connection setup and stream iteration run off caller threads. Because `main` still had `Schedulers.boundedElastic()` in both places at branch time, a companion `main` PR (`fix/anthropic-model-schedulers`) aligns `main` with the same outer scheduling.

## Change Matrix (Worktree `/tmp/agentscope-java-2.0.x-model-schedulers`)

| Artifact | Action | Change Summary |
| --- | --- | --- |
| `agentscope-core/.../model/ModelSchedulers.java` | Added | Verbatim backport from `main` (`requests`, `streams`, `responses`, `max(64, 10×CPU)`, queue `256`) |
| `agentscope-core/.../model/transport/JdkHttpTransport.java` | Modified | Inject `streamScheduler` (default `ModelSchedulers.streams()`), replace 2 `boundedElastic` sites, add `Builder.streamScheduler(Scheduler)` |
| `agentscope-core/.../model/transport/OkHttpTransport.java` | Modified | Inject `streamScheduler` (default `ModelSchedulers.streams()`), make `buildClient` static, replace 1 `boundedElastic` site, add `Builder.streamScheduler(Scheduler)` |
| `agentscope-core/.../agent/AgentBase.java` | Modified | Replace 1 `publishOn(Schedulers.boundedElastic())` with `ModelSchedulers.responses()` |
| `agentscope-extensions-model-openai/.../OpenAIChatModel.java` | Modified | Replace 2 `boundedElastic` sites (stream & non-stream `doStream0`) with `ModelSchedulers.requests()` |
| `agentscope-extensions-model-dashscope/.../DashScopeChatModel.java` | Modified | Replace 1 `boundedElastic` site (non-stream) with `ModelSchedulers.requests()` |
| `agentscope-extensions-model-ollama/.../OllamaChatModel.java` | Modified | Replace 1 `boundedElastic` site (non-stream) with `ModelSchedulers.requests()` |
| `agentscope-extensions-model-openai-official/.../OpenAIResponsesChatModel.java` | Modified | Non-stream → `ModelSchedulers.requests()`; stream → `ModelSchedulers.streams()` |
| `agentscope-extensions-model-gemini/.../GeminiChatModel.java` | Modified | Remove inner `subscribeOn`; outer → `streamEnabled ? ModelSchedulers.streams() : ModelSchedulers.requests()` |
| `agentscope-extensions-model-anthropic/.../AnthropicChatModel.java` | Modified | Remove inner `subscribeOn`; outer `responseFlux` → `streamEnabled ? ModelSchedulers.streams() : ModelSchedulers.requests()` |
| `docs/v2/{en,zh}/docs/building-blocks/model.md` | Modified | Document `ModelSchedulers` JVM properties and `Builder.streamScheduler` accurately for `2.0.x` |
| `agentscope-core/.../test/.../ModelSchedulersTest.java` | Added | Unit + child-JVM default-64, isolation (`boundedElasticSize=1`), 0/-1 property, `taskQueueCapacity`, and `AgentBase` cancel/hook tests |
| `agentscope-core/.../test/.../HttpTransportStreamSchedulerTest.java` | Added | `JdkHttpTransport`/`OkHttpTransport` null check, custom thread read, HTTP 500 error, slow-SSE cancel, and non-disposal checks |
| `agentscope-extensions-model-openai/.../test/.../OpenAIChatModelSchedulingTest.java` | Added | Fake `HttpTransport` test asserting `OpenAIChatModel` `stream(false)` runs on `agentscope-model-request-*` |
| `agentscope-extensions-model-anthropic/.../test/.../AnthropicChatModelSchedulingTest.java` | Added | `MockWebServer` + `TrackingFormatter` test asserting streaming connect/iteration on `streams()` and non-streaming kickoff on `requests()` |

## Risks / Trade-offs

- **Increased default thread ceiling on small pods (`20 → 64`)** → Daemon threads are created on demand and expire after 60s idle; in high-concurrency scenarios where memory is tightly constrained, operators can explicitly cap via `-Dagentscope.model.requestThreadCap`.
- **Single shared request pool per JVM (`1A`)** → All model instances in a JVM share `ModelSchedulers.requests()`. Mitigated because `ModelSchedulers` is isolated from application `boundedElastic`; if per-instance non-streaming pooling becomes necessary later, `Builder.requestScheduler(Scheduler)` can be designed on `main` first and backported without breaking `2.0.6`.
- **Unblocking concurrency exposes downstream HTTP transport limits** → Raising model scheduler capacity to 64–256+ can surface HTTP/2 `MAX_CONCURRENT_STREAMS` queueing or JDK 17 default 1200s keep-alive behavior; mitigated in deployment guidance by preferring `OkHttpTransport` (configured keep-alive & Dispatcher) or `HttpVersion.HTTP_1_1` with `-Djdk.httpclient.keepalive.timeout=55` on `JdkHttpTransport`.
- **`AnthropicChatModel` drift on `main`** → Resolved via companion `main` fix (`fix/anthropic-model-schedulers`) applying the same outer `streamEnabled ? ModelSchedulers.streams() : ModelSchedulers.requests()` scheduling and regression test so `2.0.6 → 2.1.0` upgrades preserve Anthropic scheduling behavior.
