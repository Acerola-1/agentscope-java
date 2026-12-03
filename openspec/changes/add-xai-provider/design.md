# Design

## Context

See proposal.md for the motivation. The xAI provider follows the existing DeepSeek, Kimi, GLM, and MiniMax SPI pattern. It configures a prefix, an environment variable, and a default base URL, then delegates to `OpenAIChatModel.builder()`. The [official Chat Completions reference](https://docs.grok.com/developers/rest-api-reference/inference/chat-completions) describes the OpenAI-compatible interface. The live smoke below records the scenarios observed on the official endpoint.

Core `XAICredential` remains unchanged (throws on `getChatModelClass()`), consistent with `DeepSeekCredential` and `KimiCredential` which also throw despite having working providers in extensions.

xAI 官方已将 Chat Completions 标为 deprecated（推荐 Responses API）。本 change 复用现有 Java Chat Completions 栈，Responses API 适配是独立后续工作。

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
The Python xAI formatter produces protobuf for gRPC. This provider uses the existing Java formatter to serialize OpenAI-style JSON for Chat Completions and parse the response. The offline fixtures exercise the Java mapping. The live smoke records the observed xAI response fields.

The provider keeps the OpenAI formatter's strict-schema support. The official endpoint accepted the strict schema in the tested model and scenarios below.

### D3: nativeStructuredOutput=true
xAI 官方 Structured Outputs 文档主要描述 Responses API 的 `text.format`。Chat Completions 的 live smoke 检查以下场景。

1. 单独发送 `response_format=json_schema`。
2. 同时发送 `json_schema` 和 `tools`。
3. 指定 named `tool_choice`。

`nativeStructuredOutput=true` 时，`supportsNativeStructuredOutputWithTools()` 默认也为 true（ChatModelBase.java:57-62）。

实测通过的模型和剩余验证范围见下文。其他模型和代理的能力仍取决于各自的端点行为。

### D4: supportsToolChoiceSpecific 条件化
官方默认地址 (`https://api.x.ai/v1`) → true。下文记录了一个模型在官方端点接受 named function choice 的实测结果。
自定义 baseUrl → false（保守降级，与 OpenAIModelProvider.java:68-76、DeepSeekModelProvider.java:68-76 一致）。
advanced option `supportsToolChoiceSpecific` 可显式覆盖。

### D5: contextWindowSize 由 builder 自动解析
Provider 不额外处理 context window。`OpenAIChatModel.Builder.build()` 已调用 `ModelContextWindows.resolve(modelName, OPENAI)`（OpenAIChatModel.java:582-585），resolve() 在 preferred table 未命中后搜索 ALL（含 GROK，ModelContextWindows.java:225-249）。

结果：grok-4.7 → 500000；完全未知模型 → 0；显式 contextWindowSize option → 覆盖。

### D6: Env variable `XAI_API_KEY`
Matches Python credential naming and xAI official docs. No fallback to `OPENAI_API_KEY` — avoids accidental cross-provider key leakage.

显式 key 有效时直接使用。缺失或空白时才查询环境变量。测试通过 `Function<String,String>` 注入环境查询，覆盖回退和缺 key 异常。

### D7: Test strategy — fake HttpTransport
Follow `KimiModelProviderTest.CapturingTransport` pattern: implement `HttpTransport` interface, capture `HttpRequest`, return canned `HttpResponse` / SSE `Flux<String>`. Covers request body assertions, streaming assembly, error mapping, and cancellation without MockWebServer or network.

测试必须断言：
- capability flags（nativeStructuredOutput、supportsToolChoiceSpecific 条件化）；
- captured request 中 named tool_choice 形状 `{"type":"function","function":{"name":"..."}}`；
- captured request 中 response_format json_schema 形状；
- env fallback 通过注入函数验证。

## Risks / Trade-offs

- [模型之间的结构化输出行为可能不同] → 单独 schema 和 schema + tools 续轮均已在一个模型上验证。调用方可通过 advanced option 覆盖结构化输出 flags。
- [自定义 baseUrl 代理可能不支持 named tool_choice] → Mitigation: 条件化降级 false，与 OpenAI/DeepSeek provider 一致。
- [流式 tool_call delta 形状可能随模型而异] → 离线 parser 测试覆盖分片和完整 tool calls。此次 live smoke 观察到完整的 function call delta。
- [#2269 precedent: maintainer declined new core credential] → Mitigation: this change touches only extensions, no core credential modification.
- [Chat Completions deprecated by xAI] → 有意取舍：最小兼容路线复用现有栈，Responses API 适配独立后续。

## Live smoke 与验证缺口

2026-12-03，直接请求官方 `https://api.x.ai/v1/chat/completions`，模型为 `grok-4.20-0309-non-reasoning`。四次请求均返回 HTTP 200。

1. 单独发送 strict `response_format=json_schema`，返回符合 schema 的 JSON。
2. 同时发送同一 schema 和 `tools`，返回 function call。用 `role=tool` 和对应的 `tool_call_id` 回传结果，下一轮返回符合 schema 的 JSON。
3. 在流式请求中指定 named `tool_choice` 并设置 `stream_options.include_usage=true`，收到工具调用 delta、独立的末尾 usage chunk 和 `[DONE]`。

实际 usage 字段包括 `prompt_tokens`、`completion_tokens`、`prompt_tokens_details.cached_tokens` 和 `completion_tokens_details.reasoning_tokens`。本次使用非推理模型，`reasoning_tokens` 为 0。

待验证范围包括 `grok-4.7`、真实 `reasoning_content`、自定义代理和 Java 到真实端点的端到端调用。默认 flags 保留为 provider 配置，真实端点证据仅覆盖上述模型和请求。
