# Tasks

Implementation is staged in worktree `/tmp/agentscope-java-2.0.x-model-schedulers` on branch `backport/2.0.x-model-schedulers` (based on `upstream/2.0.x`).

## 1. Worktree & Core Scheduling Infrastructure (`agentscope-core`)

- [x] 1.1 Create isolated git worktree `/tmp/agentscope-java-2.0.x-model-schedulers` on branch `backport/2.0.x-model-schedulers` from `upstream/2.0.x` without modifying `main` (`git worktree list` confirms branch and path).
- [x] 1.2 Backport `ModelSchedulers.java` verbatim from `main` into `agentscope-core/src/main/java/io/agentscope/core/model/ModelSchedulers.java` (`requests()`, `streams()`, `responses()`, default cap `max(64, 10 × CPU)`, queue `256`, positive validation on `agentscope.model.*` properties) and verify compilation via `mvn ... -pl agentscope-core`.
- [x] 1.3 Wire `streamScheduler` (default `ModelSchedulers.streams()`) and `Builder.streamScheduler(Scheduler)` into `JdkHttpTransport.java` and `OkHttpTransport.java` (with updated `streamScheduler` Javadoc) while preserving `2.0.x` streaming implementations (`sendInputStreamAsync`, `Flux.create`) and all existing constructor signatures; verify with `HttpTransportStreamSchedulerTest` and existing transport tests.
- [x] 1.4 Migrate `AgentBase.createEventStream()` `.publishOn(Schedulers.boundedElastic())` to `.publishOn(ModelSchedulers.responses())` and verify via `ModelSchedulersTest.IsolationProbe` and `AgentBaseTest`.

## 2. Model Extensions Migration

- [x] 2.1 Migrate `OpenAIChatModel.doStream0` (both streaming and non-streaming branches) from `Schedulers.boundedElastic()` to `ModelSchedulers.requests()`; verify via `OpenAIChatModelSchedulingTest` and `agentscope-extensions-model-openai` unit tests.
- [x] 2.2 Migrate `DashScopeChatModel` non-streaming call to `ModelSchedulers.requests()` and verify `agentscope-extensions-model-dashscope` tests pass (`482` run, `0` failed, `2` skipped).
- [x] 2.3 Migrate `OllamaChatModel` non-streaming call to `ModelSchedulers.requests()` and verify `agentscope-extensions-model-ollama` tests pass (`193` run, `0` failed, `1` skipped).
- [x] 2.4 Migrate `OpenAIResponsesChatModel` (`buildNonStreamingFlux` → `ModelSchedulers.requests()`, `buildStreamingFlux` → `ModelSchedulers.streams()`) and verify `agentscope-extensions-model-openai-official` tests pass (`291` run, `0` failed, `2` skipped).
- [x] 2.5 Consolidate `GeminiChatModel` onto outer `.subscribeOn(streamEnabled ? ModelSchedulers.streams() : ModelSchedulers.requests())` (removing redundant inner `.subscribeOn`) and verify `agentscope-extensions-model-gemini` tests pass (`156` run, `0` failed, `0` skipped).
- [x] 2.6 Migrate `AnthropicChatModel` outer `responseFlux` to `streamEnabled ? ModelSchedulers.streams() : ModelSchedulers.requests()` (removing redundant inner `.subscribeOn`) and verify `agentscope-extensions-model-anthropic` tests pass (`206` run, `0` failed, `0` skipped).

## 3. Documentation (`2.0.x` EN & ZH)

- [x] 3.1 Update `docs/v2/en/docs/building-blocks/model.md` and `docs/v2/zh/docs/building-blocks/model.md` with the "Model scheduling and concurrency" / "模型调度与并发配置" subsection covering the four `agentscope.model.*` JVM properties and `JdkHttpTransport` / `OkHttpTransport` `Builder.streamScheduler(...)` usage (without `main`-only `responseScheduler` / `responsePrefetch` claims).

## 4. Regression & Behavior Tests

- [x] 4.1 Add `agentscope-core/src/test/java/io/agentscope/core/model/ModelSchedulersTest.java` covering distinct role prefixes, `-XX:ActiveProcessorCount=2` default cap `64` across all 3 pools, child-JVM isolation with saturated `boundedElasticSize=1` and hardened blocker propagation, `0`/`-1` validation across all 4 `agentscope.model.*` properties, `taskQueueCapacity=1` rejection, and `AgentBase.stream(...)` cancellation + temporary `StreamingHook` cleanup (`13/13` passed).
- [x] 4.2 Add `agentscope-core/src/test/java/io/agentscope/core/model/transport/HttpTransportStreamSchedulerTest.java` covering `null` rejection, custom thread read, HTTP 500 error body propagation, stalled/slow-SSE cancellation, and caller-owned non-disposal for `JdkHttpTransport` and `OkHttpTransport` (`5/5` passed).
- [x] 4.3 Add `agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai/src/test/java/io/agentscope/extensions/model/openai/OpenAIChatModelSchedulingTest.java` asserting `OpenAIChatModel` `stream(false)` executes `HttpTransport.execute` on `agentscope-model-request-*` (`1/1` passed).
- [x] 4.4 Add `agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-anthropic/src/test/java/io/agentscope/extensions/model/anthropic/AnthropicChatModelSchedulingTest.java` asserting `AnthropicChatModel` streaming connect (`createStreaming`) and event iteration run on `agentscope-model-stream-*` without blocking caller subscribe, and non-streaming kickoff runs on `agentscope-model-request-*` (`2/2` passed).

## 5. Verification & Pre-PR Gates

- [x] 5.1 Verify zero remaining `Schedulers.boundedElastic` references in `agentscope-core/src/main/java/io/agentscope/core/model`, `AgentBase.java`, and `agentscope-extensions/agentscope-extensions-model` via `git grep -n "boundedElastic"` (empty output).
- [x] 5.2 Run `mvn -T1C -pl agentscope-core,agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai,agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-dashscope,agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-ollama,agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-gemini,agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-anthropic,agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai-official -am spotless:check test` in `/tmp/agentscope-java-2.0.x-model-schedulers` (`BUILD SUCCESS`: `agentscope-core` `3260/0/0/11`, `openai` `573/0/0/11`, `gemini` `156/0/0/0`, `ollama` `193/0/0/1`, `openai-official` `291/0/0/2`, `anthropic` `206/0/0/0`, `dashscope` `482/0/0/2`, new tests `13/13`, `5/5`, `1/1`, `2/2`).
- [x] 5.3 Complete independent agent review of OpenSpec artifacts (`openspec/changes/backport-2-0-x-model-schedulers/`) and worktree diff, resolve all `Blocker`, `Major`, and `Minor/Nit` findings, and stage the companion `main` fix for `AnthropicChatModel` in `/tmp/agentscope-java-main-anthropic-schedulers` (`fix/anthropic-model-schedulers`).
- [ ] 5.4 Run Mintlify/npm docs validation (`cd docs && npm test && npm run validate && npm run broken-links`) in an environment with `docs/node_modules` installed, and run full `mvn -B -T1C clean verify` if required before release.
- [x] 5.5 With explicit user authorization, open the upstream issues and PRs targeting `2.0.x` (Issue #4436, PR #4438 on `backport/2.0.x-model-schedulers`) and `main` (Issue #4437, PR #4439 on `fix/anthropic-model-schedulers`).
