# gemini-interactions-chat-model Specification

## Purpose
TBD - See archived change add-gemini-interactions-api for context and design.

## Requirements

### Requirement: Co-located Stateless Interactions Adapter and SPI Registration
The module `agentscope-extensions-model-gemini` SHALL provide `GeminiInteractionsChatModel` under package `io.agentscope.extensions.model.gemini.interactions` extending `ChatModelBase` and `GeminiInteractionsModelProvider` registered via `META-INF/services/io.agentscope.core.model.spi.ModelProvider` with `providerId = "gemini-interactions"`. Existing `GeminiChatModel` and `GeminiModelProvider` (`gemini:`) public/protected contracts and routing MUST remain unchanged.

#### Scenario: SPI resolves gemini-interactions without affecting gemini
- **WHEN** a caller resolves `gemini-interactions:gemini-2.5-flash` and `gemini:gemini-2.5-flash` via `ModelProvider` / `ModelRegistry`
- **THEN** `gemini-interactions:` returns a `GeminiInteractionsChatModel` instance and `gemini:` continues returning `GeminiChatModel`

### Requirement: Shared Client Construction via GeminiClientFactory
`GeminiChatModel` and `GeminiInteractionsChatModel` SHALL share client initialization through `io.agentscope.extensions.model.gemini.GeminiClientFactory`, preserving `baseUrl` merging into `HttpOptions`, `ProxyConfig` merging into `ClientOptions` (with the existing warning when both specify proxy settings), Vertex AI fields, credentials, and API key handling.

#### Scenario: Existing GeminiChatModel proxy and HTTP options behavior preserved
- **WHEN** `GeminiChatModel` is built with `baseUrl`, `httpOptions`, `proxy`, or `clientOptions`
- **THEN** all existing `GeminiChatModelTest` behaviors and proxy precedence warnings remain identical

### Requirement: Strict Stateless Invocation and Fail-Fast Validation
`GeminiInteractionsChatModel` SHALL always send `CreateModelInteraction.store = false` and `CreateInteractionRequest.automaticContinuation = false` on every request, sending the full formatted `List<Step>` history each turn. Every request SHALL reject non-empty `additionalBodyParams` (including `store` and `previous_interaction_id`), unsupported `GenerateOptions`, and per-request connection overrides (`baseUrl`, `apiKey`, `httpOptions`, `clientOptions`, `credentials`, `project`, `location`, `vertexAI`) before calling the SDK.

#### Scenario: Disallowed body params or per-request connection overrides fail fast
- **WHEN** a request specifies `additionalBodyParams` (e.g., `store`, `previous_interaction_id`) or per-request `apiKey`/`baseUrl`/`httpOptions`/`clientOptions`
- **THEN** request mapping throws `IllegalArgumentException` (or surfaces a `GeminiInteractionsModelException` in the reactive stream) without invoking `Client.interactions.create`

#### Scenario: Every SDK request forces stateless non-continuing flags
- **WHEN** `GeminiInteractionsChatModel` executes either `stream` or `call`
- **THEN** `CreateModelInteraction.store()` is `false`, `CreateModelInteraction.stream()` matches the invocation mode, and `CreateInteractionRequest.automaticContinuation()` is `false`

### Requirement: Multimodal Input, Mid-Conversation System Messages, and Thought Signature Round-Tripping
`InteractionsRequestMapper` SHALL convert AgentScope `Msg` blocks (`TextBlock`, `ImageBlock`, `AudioBlock`, `VideoBlock`, `DocumentBlock`, `DataBlock`, `HintBlock`) into `com.google.genai.gaos.models.interactions.Step` and `Content` payloads. Leading `SYSTEM` messages map to `systemInstruction`; mid-conversation `SYSTEM` messages map to `UserInputStep`. `ThinkingBlock` metadata under key `gemini.interactions.thoughts` (`List<Map<String, Object>>` containing `"signature"` and optional `"summary"`) SHALL round-trip into `ThoughtStep` items before assistant text/tool calls, including summary-less signature-only `ThoughtStep`s when `includeThoughts=false`.

#### Scenario: Multi-turn thinking with signature and tool calls round-trips
- **WHEN** an assistant turn emits signed `ThoughtStep` items (with or without summary text) followed by `FunctionCallStep`s or `ModelOutputStep` text
- **THEN** parsing preserves ordered `gemini.interactions.thoughts` entries in `ThinkingBlock.metadata`, and subsequent turns replay exact `ThoughtStep` objects before `FunctionCallStep` / `ModelOutputStep`

#### Scenario: Mid-conversation system message preserved in history
- **WHEN** a `MsgRole.SYSTEM` message appears after initial user/assistant turns
- **THEN** it is encoded as a `UserInputStep` in `input` rather than discarded or overwritten onto `systemInstruction`

### Requirement: Local Function Calling and Native Structured Output
The adapter SHALL map `ToolSchema` definitions to `Function` tools and `ToolChoice` (`AUTO`, `ANY`, `NONE`, `Specific`) to Interactions `GenerationConfig.toolChoice`. `FunctionCallStep`s MUST map to `ToolUseBlock`s (guaranteeing non-null `id`, `name`, `arguments`, and emitting zero-argument calls on `StepStop` when no `ArgumentsDelta` arrived), and `ToolResultBlock`s MUST map to `FunctionResultStep` supporting both string and multimodal `FunctionResultSubcontent`. `ResponseFormat` JSON schemas SHALL map to `TextResponseFormat` with `APPLICATION_JSON`. Server tools and deferred tool search are out of scope and rejected if configured.

#### Scenario: Zero-argument tool call in streaming and non-streaming modes
- **WHEN** the model streams `StepStart(FunctionCallStep)` followed by `StepStop` with zero `ArgumentsDelta` events
- **THEN** `InteractionsStreamingAssembler` emits a `ToolUseBlock` on `StepStop` matching the non-streaming `ToolUseBlock`

#### Scenario: Structured output JSON serialization matches Interactions schema
- **WHEN** `GenerateOptions.responseFormat` provides a JSON schema
- **THEN** `CreateModelInteraction.responseFormat` serializes to `{"type":"text","mime_type":"application/json","schema":...}` via `JSON.getMapper()`

### Requirement: Streaming SSE Assembly, Usage Accounting, Finish Reasons, and Error Translation
`InteractionsStreamingAssembler` and `InteractionsResponseParser` SHALL normalize all 7 `InteractionSSEEvent` variants (`InteractionCreatedEvent`, `StepStart`, `StepDelta`, `StepStop`, `InteractionStatusUpdate`, `InteractionCompletedEvent`, `ErrorEvent`) and terminal `Interaction` objects identically:
- `Usage` prefers terminal/status total token fields without double-counting per-step usage.
- `InteractionStatus.REQUIRES_CONTINUATION` maps to finish reason `"max_tokens"` and preserves `continuation_token` in response metadata.
- Reactor stream cancellation closes the SDK `EventStream`.
- `ErrorEvent`, `GaosBaseException`, `ApiException`, `GenAiIOException`, and SDK JSON deserialization errors translate via `InteractionsErrorTranslator` into `GeminiInteractionsModelException` honoring `ModelUtils.moduleRetryOn()` (retryable vs non-retryable).

#### Scenario: Stream cancellation closes EventStream
- **WHEN** a downstream Reactor subscriber cancels during streaming
- **THEN** `EventStream.close()` is invoked via `doFinally`

#### Scenario: Usage not double-counted across StepStop and InteractionCompletedEvent
- **WHEN** SSE emits per-step `StepStop` usage alongside `InteractionCompletedEvent` total `Usage`
- **THEN** cumulative `ChatUsage` reflects the authoritative total usage without adding step usage on top of totals
