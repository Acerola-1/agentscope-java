# Design

## Context

See `proposal.md` for motivation and scope. Baseline is `main` at `7078e2329` (2026-12-23), which already ships `OpenAIModelProvider`, `DeepSeekModelProvider`, `GLMModelProvider`, `KimiModelProvider`, `MiniMaxModelProvider`, and `XAIModelProvider` (`#4600`) inside `agentscope-extensions-model-openai`.

Two ecosystem references inform this design:
- Python `agentscope-ai/agentscope` currently has no built-in SiliconFlow model or credential class.
- `agentscope-ai/QwenPaw` ships a thin `SiliconFlowProvider(OpenAIProvider)` with zero wire-protocol overrides, empty preset model lists, dual CN/Intl UI cards, and PR `#9269` relaxing key-prefix validation from `sk-` to `["pk-", "sk-"]`.

Hard constraint: strictly add-only inside `agentscope-extensions-model-openai` plus additive docs/nav updates. Zero edits to `agentscope-core`, shared OpenAI DTOs/converter/parser, BOM, or distribution.

## Goals / Non-Goals

**Goals:**
- Provide a first-class `siliconflow:<model>` SPI entry matching existing `compat/*` providers in structure and ergonomics.
- Support both new `pk-` and legacy `sk-` API keys without prefix coupling.
- Apply only minimal, model-agnostic compatibility fixes needed across heterogeneous SiliconFlow-hosted models.
- Verify the full wire contract offline via a fake `HttpTransport`.

**Non-Goals:**
- No standalone Maven module, no `SiliconFlowCredential`, no Spring Boot Starter.
- No static model catalog or `/v1/models` discovery endpoint.
- No model-name-prefix formatter dispatch (e.g., auto-switching on `deepseek-ai/` or `Pro/`).
- No `SiliconFlowMultiAgentFormatter` (callers may pass one via `ModelCreationContext`).
- No modification of shared `OpenAIChatFormatter`, `OpenAIMessageConverter`, `OpenAIRequest`, or `OpenAIClient`.

## Decisions

### D1: Package and module placement (`compat/siliconflow`)
Place `SiliconFlowModelProvider` and `SiliconFlowFormatter` under `io.agentscope.extensions.model.openai.compat.siliconflow` inside `agentscope-extensions-model-openai`, and append the provider class to `META-INF/services/io.agentscope.core.model.spi.ModelProvider`.

*Alternative rejected*: standalone `agentscope-extensions-model-siliconflow` module. Adds POM, BOM, distribution, and shade-sync overhead for two thin classes that fully reuse the OpenAI HTTP stack.

### D2: Single prefix `siliconflow:` + `SILICONFLOW_BASE_URL` env override
Use one provider id (`siliconflow`) defaulting to China (`https://api.siliconflow.cn/v1`), with International (`https://api.siliconflow.com/v1`) or custom endpoints supplied via `ModelCreationContext.baseUrl` or `SILICONFLOW_BASE_URL`.

*Rationale*: Matches Java `ModelRegistry` conventions (`OpenAIModelProvider` supports `OPENAI_BASE_URL`; Kimi, GLM, MiniMax, and DashScope all use a single prefix with `baseUrl` override for CN/Intl endpoints). By contrast, `QwenPaw` splits `siliconflow-cn` / `siliconflow-intl` only because its console UI locks URL inputs (`freeze_url=True`).

*Alternative rejected*: dual `siliconflow-cn:` / `siliconflow-intl:` prefixes. Introduces a Java-specific regional prefix split inconsistent with every other provider in `ModelRegistry`.

### D3: Prefix-agnostic key resolution with injectable env lookup
Mirror `XAIModelProvider` / `GLMModelProvider` by exposing a package-private `create(String modelId, ModelCreationContext context, Function<String, String> env)` overload and `resolveApiKey(...)` helper. Accept any non-blank token (`pk-`, `sk-`, etc.) and pass it straight through to `Authorization: Bearer <key>` via `OpenAIClient`.

*Rationale*: Avoids breaking when SiliconFlow rotates or introduces new key formats (as happened with `pk-`), and allows unit tests to verify env fallback without mutating process environment variables.

### D4: Top-level `enable_thinking` mapping with user-wins precedence
Map `ModelCreationContext.getEnableThinking()` (`true`/`false`) to a top-level boolean `additionalBodyParam("enable_thinking", thinkingEnabled)`, and merge under caller `GenerateOptions` via `GenerateOptions.mergeOptions(userOptions, siliconFlowDefaults)`. Omit `enable_thinking` when unset.

*Rationale*: Unlike DeepSeek/GLM/Volcengine's nested `thinking: {"type": "enabled"|"disabled"}` object, SiliconFlow's Chat Completions API uses a top-level boolean `enable_thinking` alongside `thinking_budget` and `reasoning_effort` (both already handled by `OpenAIChatFormatter`).

### D5: Minimal `SiliconFlowFormatter extends OpenAIChatFormatter` (3 rules, zero model-name branching)
1. `supportsStrict()` returns `false` — omits `strict` from tool definitions to avoid HTTP 400 rejections across hosted open-weight models (matches `DeepSeekFormatter`, `GLMFormatter`, and `MiniMaxFormatter`).
2. `convertMessage(Msg, boolean)` delegates to `super`, then on `ASSISTANT` turns joins all non-empty `ThinkingBlock`s with `"\n"` into `reasoning_content` (matches `VolcengineFormatter`). Intentionally does **not** backfill `reasoning_content: ""` when no thinking block is present, to avoid upsetting non-reasoning models; callers hitting strict DeepSeek empty-turn checks can override with `DeepSeekFormatter` via `ModelCreationContext`.
3. `applyMaxTokens(...)` maps `maxCompletionTokens` to `max_tokens` when `maxTokens` is unset and clears `max_completion_tokens` (matches SiliconFlow's documented `max_tokens` parameter and `GLMFormatter`). When both are set, preserves `max_tokens` and clears `max_completion_tokens`.

*Alternatives rejected*:
- Pure `OpenAIChatFormatter` reuse (as in `add-xai-provider`): leaves `strict: true` and `max_completion_tokens` risks on an aggregator hosting heterogeneous open models.
- Model-prefix formatter routing (e.g., `deepseek-ai/*` -> `DeepSeekFormatter`): brittle against namespace variants (`Pro/`, `LoRA/`, fine-tuned IDs) and high maintenance burden as hosted models change.

### D6: Conservative capability defaults (`nativeStructuredOutput=false`, `supportsToolChoiceSpecific=false`)
Default both flags to `false` on both default and custom endpoints, mirroring `VolcengineModelProvider`. Callers opt in via `ModelCreationContext` options when their target model is verified to support `json_schema` or named `tool_choice`.

*Rationale*: SiliconFlow hosts heterogeneous models (reasoning LLMs, VLMs, OCR, and small free models) and there is no default-running CI regression against SiliconFlow.

### D7: Automatic context window resolution via existing core table
Do not hardcode a model table or call `contextWindowSize` in the provider. `OpenAIChatModel.Builder.build()` already invokes `ModelContextWindows.resolve(modelName, OPENAI)`, which splits on `'/'` and searches all vendor tables (`DASHSCOPE`, `DEEPSEEK`, `GLM`, `KIMI`, `MINIMAX`, etc.).

### D8: Offline fake-`HttpTransport` test strategy + explicit live-smoke tracking
Follow `XAIModelProviderTest` / `VolcengineModelProviderTest`: use an in-memory capturing `HttpTransport` with canned JSON and SSE `Flux<String>` (no network or port binding). Treat a live smoke test using a real `pk-` `SILICONFLOW_API_KEY` as an optional follow-up verification gate; if unavailable at apply time, explicitly record remaining live-verification gaps instead of claiming online confirmation.

## Risks / Trade-offs

- [Hosted DeepSeek thinking model rejects synthetic assistant turns lacking `reasoning_content`] -> Mitigation: Document overriding the formatter with `DeepSeekFormatter` via `ModelCreationContext.component(Formatter.class, ...)`.
- [Conservative capability defaults bypass native `json_schema` or named `tool_choice` on models that do support them] -> Mitigation: Document explicit context opt-in (`nativeStructuredOutput`, `supportsToolChoiceSpecific`).
- [No real `pk-` key smoke test yet] -> Mitigation: Offline tests verify the wire contract; live verification of `enable_thinking`, `thinking_budget`, SSE `reasoning_content`, `stream_options.include_usage`, `max_tokens`, and tool calling without `strict` is tracked in `tasks.md` as an optional/gap-recording step.
- [No `SiliconFlow` prefix in Python upstream yet] -> Mitigation: Deliberately scoped to a minimal, add-only `compat/siliconflow` adapter with zero core impact so alignment with any future Python implementation stays trivial.

## Migration Plan

Strictly additive. Rollback requires removing the single SPI line from `META-INF/services/io.agentscope.core.model.spi.ModelProvider` and deleting the new `compat/siliconflow` source/test files and additive doc entries. No existing providers or serialized state are affected.
