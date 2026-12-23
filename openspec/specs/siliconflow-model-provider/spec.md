# siliconflow-model-provider Specification

## Purpose
Defines the observable contract for resolving and calling SiliconFlow (硅基流动) OpenAI-compatible chat models via `siliconflow:<model>`, covering prefix-agnostic API key handling (`pk-` and `sk-`), CN default and International/custom endpoint overrides, thinking-mode mapping, minimal compatibility formatting, conservative capability defaults, and automatic context window resolution.

## Requirements

### Requirement: SPI discovery and model id resolution
The system SHALL register a SiliconFlow model provider via Java ServiceLoader so that `siliconflow:<model>` resolves to an OpenAI-compatible chat model that sends the bare `<model>` identifier (including slash-namespaced names) in the request `model` field. Empty, blank, null, or foreign-prefixed ids SHALL be rejected.

#### Scenario: Resolve slash-namespaced model id
- **WHEN** a caller resolves `siliconflow:deepseek-ai/DeepSeek-V4-Flash` or `siliconflow:Pro/Qwen/Qwen3-32B`
- **THEN** the provider accepts the id and sends `model` equal to `deepseek-ai/DeepSeek-V4-Flash` or `Pro/Qwen/Qwen3-32B` in the request body

#### Scenario: Reject empty, blank, null, or foreign prefix ids
- **WHEN** a caller checks or resolves `null`, `""`, `"siliconflow:"`, `"siliconflow:   "`, `"siliconflow:\u3000"`, or `"openai:gpt-4"`
- **THEN** the provider rejects the id (including Unicode whitespace-only suffixes) and does not create a model

### Requirement: Credential resolution and prefix-agnostic API keys
The system SHALL resolve the bearer credential from `ModelCreationContext.apiKey` first and fall back to `SILICONFLOW_API_KEY`. The provider SHALL NOT restrict API key prefixes and SHALL send `pk-`, `sk-`, or any non-blank key verbatim in `Authorization: Bearer <key>`. When neither source provides a key, resolution SHALL fail with an error naming `SILICONFLOW_API_KEY`.

#### Scenario: Accept pk- and sk- API keys verbatim
- **WHEN** a model is created with a `pk-` key or an `sk-` key
- **THEN** resolution succeeds and the outgoing request header `Authorization` equals `Bearer <key>` verbatim

#### Scenario: Environment key fallback
- **WHEN** no API key is supplied in creation context and `SILICONFLOW_API_KEY` is set
- **THEN** the resolved model uses the `SILICONFLOW_API_KEY` value as the bearer credential

#### Scenario: Context key overrides environment key
- **WHEN** both `ModelCreationContext.apiKey` and `SILICONFLOW_API_KEY` are present
- **THEN** the resolved model uses the context API key

#### Scenario: Missing key fails clearly
- **WHEN** neither `ModelCreationContext.apiKey` nor `SILICONFLOW_API_KEY` provides a non-blank value (including Unicode whitespace-only values such as `"\u3000"`)
- **THEN** direct `SiliconFlowModelProvider.create(...)` throws `IllegalStateException` with a message containing `SILICONFLOW_API_KEY`, and public `ModelRegistry.resolve(...)` wraps that `IllegalStateException` in `IllegalArgumentException` whose message contains `SILICONFLOW_API_KEY` and whose cause is that `IllegalStateException`

### Requirement: Default CN endpoint and International or custom overrides
The system SHALL resolve the base URL in precedence order `ModelCreationContext.baseUrl` > `SILICONFLOW_BASE_URL` > `https://api.siliconflow.cn/v1`, resulting in `/v1/chat/completions` by default. Callers SHALL be able to override `endpointPath` and `stream`; `stream` SHALL default to `true`.

#### Scenario: Default China endpoint join
- **WHEN** a model is created with no base URL in context and no `SILICONFLOW_BASE_URL` environment variable
- **THEN** the request URL is `https://api.siliconflow.cn/v1/chat/completions`

#### Scenario: International endpoint via environment variable
- **WHEN** `SILICONFLOW_BASE_URL` is set to `https://api.siliconflow.com/v1` and no context base URL is provided
- **THEN** the request URL is `https://api.siliconflow.com/v1/chat/completions`

#### Scenario: Context baseUrl and endpointPath override environment
- **WHEN** `ModelCreationContext` supplies a custom `baseUrl` and `endpointPath` while `SILICONFLOW_BASE_URL` is also set
- **THEN** the request URL uses the context `baseUrl` and `endpointPath`

#### Scenario: Stream defaults to true and can be disabled
- **WHEN** a model is created with `stream` unset versus explicitly set to `false`
- **THEN** requests default to `stream: true` when unset and send `stream: false` when explicitly disabled

### Requirement: Thinking mode and reasoning parameter mapping
When `ModelCreationContext.enableThinking` is `true` or `false`, the system SHALL emit a top-level boolean `enable_thinking` request field with the matching value; when unset, it SHALL omit `enable_thinking`. A caller-supplied `additionalBodyParam("enable_thinking", ...)` SHALL take precedence. `thinkingBudget` and `reasoningEffort` SHALL pass through as `thinking_budget` and `reasoning_effort`.

#### Scenario: Enable and disable thinking mode
- **WHEN** a model is created with `enableThinking` set to `true` or `false`
- **THEN** the captured request body contains top-level `"enable_thinking": true` or `"enable_thinking": false` respectively

#### Scenario: Omit enable_thinking when unset
- **WHEN** neither `enableThinking` nor a caller `enable_thinking` body param is set
- **THEN** the captured request body contains no `enable_thinking` field

#### Scenario: Caller additionalBodyParam wins
- **WHEN** `enableThinking` is `true` and caller options supply `additionalBodyParam("enable_thinking", false)`
- **THEN** the captured request body contains `"enable_thinking": false`

#### Scenario: Thinking budget and reasoning effort passthrough
- **WHEN** caller options supply `thinkingBudget` and `reasoningEffort`
- **THEN** the captured request body contains matching `thinking_budget` and `reasoning_effort` fields

### Requirement: Minimal compatibility formatting
By default, SiliconFlow requests SHALL omit `strict` from tool definitions, join all non-empty assistant `ThinkingBlock`s with `\n` into `reasoning_content` (omitting the field when none are non-empty), and map `maxCompletionTokens` to `max_tokens` while omitting `max_completion_tokens`. A caller-supplied `Formatter` component in `ModelCreationContext` SHALL override this default.

#### Scenario: Tool definitions omit strict
- **WHEN** a request includes a tool schema with `strict` enabled
- **THEN** the serialized tool definition in the request body omits the `strict` field

#### Scenario: Multi-block thinking history joins with newline
- **WHEN** an assistant history message contains thinking blocks `A` and `B` alongside a tool call
- **THEN** the replayed assistant message contains `"reasoning_content": "A\nB"` and preserves `tool_calls`

#### Scenario: Empty or absent thinking omits reasoning_content
- **WHEN** an assistant history message contains no non-empty `ThinkingBlock`
- **THEN** the replayed assistant message has no `reasoning_content` field

#### Scenario: maxCompletionTokens maps to max_tokens
- **WHEN** caller options set only `maxCompletionTokens` (for example `1024`)
- **THEN** the request body contains `"max_tokens": 1024` and omits `max_completion_tokens`

#### Scenario: maxTokens preserved when both limits are set
- **WHEN** caller options set both `maxTokens` (for example `512`) and `maxCompletionTokens` (for example `1024`)
- **THEN** the request body contains `"max_tokens": 512` and omits `max_completion_tokens`

#### Scenario: Custom formatter component overrides default
- **WHEN** a caller supplies a custom `Formatter` component in `ModelCreationContext`
- **THEN** the created model uses that formatter instead of the default SiliconFlow formatter

### Requirement: Streaming usage, tool calling, and error handling
Streaming calls SHALL request `stream_options.include_usage = true`, absorb a trailing usage-only chunk without emitting an extra content message, and leave usage null when absent. Tool calls (including streamed argument fragments) and multi-round `tool` role results with `tool_call_id` SHALL round-trip cleanly. HTTP errors and Reactor cancellation SHALL propagate to subscribers.

#### Scenario: Streaming usage-only tail absorbed
- **WHEN** a streaming response emits a text delta followed by a chunk with empty choices and a usage object
- **THEN** the request includes `"stream_options": {"include_usage": true}`, the accumulated usage matches the tail chunk, and no extra content message is emitted

#### Scenario: Absent streaming usage stays null
- **WHEN** a streaming response completes without any usage object
- **THEN** the accumulated response usage is null

#### Scenario: Fragmented streamed tool call and multi-round replay
- **WHEN** a stream returns fragmented `tool_calls` chunks and a follow-up turn supplies a tool result for the same id
- **THEN** fragments accumulate into one tool-use block and the next request replays an assistant `tool_calls` turn plus a `tool` role message carrying the matching `tool_call_id`

#### Scenario: HTTP 429 error and cancellation propagate
- **WHEN** the transport returns HTTP 429 or the downstream subscriber cancels the streaming `Flux`
- **THEN** the error propagates as a failure signal and cancellation terminates the underlying stream subscription

### Requirement: Conservative capability defaults and opt-in overrides
The created model SHALL default both `supportsNativeStructuredOutput()` and `supportsToolChoiceSpecific()` to `false` regardless of whether the default or a custom `baseUrl` is used. Callers SHALL be able to enable either capability via `ModelCreationContext` options.

#### Scenario: Defaults are conservative
- **WHEN** a model is resolved with either the default CN endpoint or a custom base URL and no capability options
- **THEN** both `supportsNativeStructuredOutput()` and `supportsToolChoiceSpecific()` return `false`

#### Scenario: Caller explicitly opts in
- **WHEN** a caller sets context options `nativeStructuredOutput` and `supportsToolChoiceSpecific` to `true`
- **THEN** the created model reports both capabilities as `true`

### Requirement: Automatic context window resolution
The provider SHALL NOT maintain a hardcoded model catalog and SHALL rely on the builder's existing context window resolution across known vendor tables (tolerating slash namespaces). Completely unknown models SHALL resolve to `0`, and an explicit `contextWindowSize` context option SHALL override the resolved value.

#### Scenario: Known slash-namespaced models resolve automatically
- **WHEN** models `siliconflow:deepseek-ai/DeepSeek-V4-Flash` and `siliconflow:Qwen/Qwen3-32B` are resolved without `contextWindowSize`
- **THEN** their reported context window sizes are `1000000` and `131072` respectively

#### Scenario: Unknown model falls back to zero and option overrides
- **WHEN** `siliconflow:custom/unknown-model` is resolved with no option versus with `contextWindowSize` set to `65536`
- **THEN** the context window size is `0` without the option and `65536` with the option
