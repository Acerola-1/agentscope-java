# Design

## Context

See proposal.md — Why. The Java OpenAI-compatible stack (`OpenAIChatModel` + `OpenAIChatFormatter` + `OpenAIClient`) already handles every chat field xAI's REST endpoint exposes. Four compat providers (DeepSeek, Kimi, GLM, MiniMax) follow an identical pattern: SPI class with prefix/env/default-baseUrl, delegating to `OpenAIChatModel.builder()`. The xAI provider is the fifth instance of this pattern.

Core `XAICredential` remains unchanged (throws on `getChatModelClass()`), consistent with `DeepSeekCredential` and `KimiCredential` which also throw despite having working providers in extensions.

xAI 官方已将 Chat Completions 标为 deprecated（推荐 Responses API）。本 change 有意选择 Chat Completions 最小兼容路线：现有 Java 栈完整覆盖，Responses API 适配是独立后续工作。

## Goals / Non-Goals

**Goals:**
- `ModelRegistry.resolve("xai:grok-4.7")` works out of the box with `XAI_API_KEY` env.
- Zero new dependencies; zero core module changes.
- Offline test suite proves request/response contract without network.
- Docs parity with DeepSeek/Kimi in model.md provider table.
- Live smoke 验证 structured output 兼容性作为完成门槛（或明确标记缺口）。

**Non-Goals:**
- Native xAI gRPC SDK integration.
- Server-side agentic tools (web search, X search, code execution) — 本 change 只覆盖 Chat Completions client-side chat 子集。
- Realtime/voice API — separate protocol, explicitly excluded.
- XAICredential baseUrl field addition — deferred; provider self-contains the default.
- XAIFormatter subclass — no REST-specific quirk identified; reuse OpenAIChatFormatter.
- thinking_enable=False guard — SDK-only constraint, REST endpoint behavior unverified.
- Responses API 适配 — 独立后续工作。

## Decisions

### D1: Package placement `compat/xai`
Follows existing `compat/deepseek`, `compat/kimi`, `compat/glm`, `compat/minimax`. Keeps all OpenAI-compatible providers in one module, one SPI services file.

Alternative considered: standalone `agentscope-extensions-model-xai` module. Rejected — adds POM/BOM/distribution/shade-sync overhead for a single class that reuses the OpenAI stack entirely.

### D2: Reuse OpenAIChatFormatter, no subclass
Python xAI formatter outputs protobuf for gRPC; the REST endpoint accepts standard OpenAI JSON. Java's existing formatter already handles reasoning_content, reasoning_details, tool_calls fragments, tool results, images, and usage. No xAI-specific transformation needed.

Alternative considered: XAIFormatter overriding `supportsStrict()` to false. Rejected — no evidence xAI rejects strict; keep true (OpenAI default) and let live smoke verify.

### D3: nativeStructuredOutput=true（乐观，需验证）
xAI 官方 Structured Outputs 文档主要描述 Responses API 的 `text.format`，不能直接证明 legacy Chat Completions 支持 `response_format=json_schema`。乐观设 true，但 live smoke 必须覆盖：
1. 单独 json_schema response_format；
2. json_schema + tools 同时存在；
3. named tool_choice。

注意：`nativeStructuredOutput=true` 会让 `supportsNativeStructuredOutputWithTools()` 默认也为 true（ChatModelBase.java:57-62），风险不只是单独结构化输出。

若 live smoke 无法执行，必须明确保留验证缺口，不能将 REST 兼容性写成已证实事实。若验证失败，flip to false 是一行跟进。

### D4: supportsToolChoiceSpecific 条件化
官方默认地址 (`https://api.x.ai/v1`) → true（官方 Function Calling 文档明确支持 named function choice）。
自定义 baseUrl → false（保守降级，与 OpenAIModelProvider.java:68-76、DeepSeekModelProvider.java:68-76 一致）。
advanced option `supportsToolChoiceSpecific` 可显式覆盖。

### D5: contextWindowSize 由 builder 自动解析
Provider 不额外处理 context window。`OpenAIChatModel.Builder.build()` 已调用 `ModelContextWindows.resolve(modelName, OPENAI)`（OpenAIChatModel.java:582-585），resolve() 在 preferred table 未命中后搜索 ALL（含 GROK，ModelContextWindows.java:225-249）。

结果：grok-4.7 → 500000；完全未知模型 → 0；显式 contextWindowSize option → 覆盖。

### D6: Env variable `XAI_API_KEY`
Matches Python credential naming and xAI official docs. No fallback to `OPENAI_API_KEY` — avoids accidental cross-provider key leakage.

测试中 env fallback 使用 `GLMModelProvider.resolveApiKey(context, Function<String,String>)` 注入模式（GLMModelProvider.java:123-128），不修改真实进程环境变量。

### D7: Test strategy — fake HttpTransport
Follow `KimiModelProviderTest.CapturingTransport` pattern: implement `HttpTransport` interface, capture `HttpRequest`, return canned `HttpResponse` / SSE `Flux<String>`. Covers request body assertions, streaming assembly, error mapping, and cancellation without MockWebServer or network.

测试必须断言：
- capability flags（nativeStructuredOutput、supportsToolChoiceSpecific 条件化）；
- captured request 中 named tool_choice 形状 `{"type":"function","function":{"name":"..."}}`；
- captured request 中 response_format json_schema 形状；
- env fallback 通过注入函数验证。

## Risks / Trade-offs

- [xAI REST may reject json_schema or json_schema+tools] → Mitigation: live smoke 作为 tracked 完成门槛覆盖三种场景。若无法执行则明确标记缺口。nativeStructuredOutput 是 builder flag，flip to false 是一行跟进。
- [nativeStructuredOutputWithTools 联动风险] → Mitigation: live smoke 必须覆盖 tools+json_schema 组合，不能只测单独 json_schema。
- [自定义 baseUrl 代理可能不支持 named tool_choice] → Mitigation: 条件化降级 false，与 OpenAI/DeepSeek provider 一致。
- [xAI REST streaming may not include tool_call deltas (SDK doesn't)] → Mitigation: Java parser already handles both fragmented and complete tool_calls in chunks.
- [Usage field naming差异] → Mitigation: Java parser reads OpenAI-standard field names. Live smoke confirms actual REST shape.
- [#2269 precedent: maintainer declined new core credential] → Mitigation: this change touches only extensions, no core credential modification.
- [Chat Completions deprecated by xAI] → 有意取舍：最小兼容路线复用现有栈，Responses API 适配独立后续。

## Open Questions

（已全部关闭。官方文档确认：named tool_choice 支持、stream_options.include_usage=true 支持。reasoning_content 在 SSE delta 中的行为影响测试 fixture 但不影响 provider 代码——parser 已处理两种形状。）

## 验证缺口（2026-12-03 标记）

Live smoke（task 4.1）尚未执行，无可用 XAI_API_KEY。以下能力声明为**乐观假设，未经真实端点证实**：

1. `response_format=json_schema` 在 Chat Completions 端点可用（官方 Structured Outputs 文档主要描述 Responses API）。
2. `json_schema + tools` 组合可用（nativeStructuredOutputWithTools 联动）。
3. named `tool_choice` 在自定义代理端点可用（官方端点已确认，代理未验证）。

nativeStructuredOutput=true 和 supportsToolChoiceSpecific=true（官方端点）保持乐观设置。若后续 live smoke 失败，flip to false 是一行跟进。不得将上述 REST 兼容性写成已证实事实。
