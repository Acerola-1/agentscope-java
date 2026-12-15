## Context

- Repository baseline: `main` (`816f98ffe`), `google-genai` `2.6.0` locked in `agentscope-dependencies-bom/pom.xml`.
- Bytecode inspection (`javap`) of `google-genai-2.6.0.jar` established exact SDK types under `com.google.genai.gaos.models.interactions.*` and client behavior:
  - `client.interactions.create(CreateInteractionRequest)` returns `CreateInteractionResponse` containing either `.interaction()` (`Optional<Interaction>`) or `.events()` (`EventStream<InteractionSSEStreamEvent>` implementing `Iterable` + `AutoCloseable`).
  - `Interactions.create(CreateInteractionRequestBody, boolean)` passes its boolean parameter to `automaticContinuation`, NOT `stream`. Requests must always use `CreateInteractionRequest.builder().body(...).automaticContinuation(false).build()`.
  - `Client.<init>` sets `RetryConfig.noRetries()` and picks `v1` (Developer API) or `v1beta1` (Vertex AI) automatically.
  - `InteractionSseEventInteraction` and `InteractionStatusUpdate` throw `IllegalArgumentException` in their Jackson `@JsonCreator` if `id`/`interactionId` or `status` is JSON `null`/omitted (`id: ""` is valid).

## Goals / Non-Goals

- **Goals**:
  - Ship a self-contained, thoroughly tested stateless Slice 1 adapter in `agentscope-extensions-model-gemini` under `io.agentscope.extensions.model.gemini.interactions`.
  - Keep `GeminiChatModel`, `GeminiModelProvider`, POMs, BOM, starter, and repo docs untouched.
  - Maintain full `ChatModelBase` / `ReasoningContext` compatibility across streaming and non-streaming execution.
- **Non-Goals**:
  - Stateful (`store=true`, `previous_interaction_id`), `automaticContinuation=true`, server tools (`GoogleSearch`, `CodeExecution`, etc.), `ToolSearchMode.DEFERRED`/`CLIENT`, agent/background execution, Spring Boot starter wiring, and user docs (all tracked for subsequent slices outside Slice 1).

## Architectural Decisions

1. **Co-located Subpackage & Shared Client Factory**:
   - Place the adapter in `io.agentscope.extensions.model.gemini.interactions` inside `agentscope-extensions-model-gemini`.
   - Extract `public final class GeminiClientFactory` (marked `@hidden` / internal) in `io.agentscope.extensions.model.gemini` for `httpOptions`/`clientOptions`/proxy/Vertex/API-key construction so `GeminiChatModel` delegates to it with zero behavioral change.
2. **Independent SPI Provider**:
   - `GeminiInteractionsModelProvider` exposes `providerId = "gemini-interactions"` alongside `GeminiModelProvider` (`"gemini"`) in `META-INF/services/io.agentscope.core.model.spi.ModelProvider`.
3. **Request Mapping & Fail-Fast Guards**:
   - Hardcode `store=false` on `CreateModelInteraction` and `automaticContinuation=false` on `CreateInteractionRequest`.
   - Reject any `additionalBodyParams`, unsupported `GenerateOptions` (`topK`, `presencePenalty`, `frequencyPenalty`, `executionConfig` overrides, etc. outside supported subset — matching `GenerateOptions` fields supported by Interactions `GenerationConfig`), and per-request connection overrides (`baseUrl`, `apiKey`, `httpOptions`, `clientOptions`, `credentials`, `project`, `location`, `vertexAI`).
   - Encode leading `SYSTEM` messages into `systemInstruction`; encode mid-conversation `SYSTEM` messages as `UserInputStep` so instructions are never silently dropped.
   - Replay `ThinkingBlock.metadata.get("gemini.interactions.thoughts")` as ordered `ThoughtStep(signature, summary)` items ahead of assistant `ModelOutputStep`/`FunctionCallStep`, preserving signature-only `ThoughtStep`s when `includeThoughts=false`.
   - Validate non-null `FunctionCallStep(id, name, arguments)` and `FunctionResultStep(callId, name, isError, result)`.
   - Wrap JSON Schema structured output using `TextResponseFormat.builder().mimeType(APPLICATION_JSON).schema(...)` inside `CreateModelInteractionResponseFormat.of(ResponseFormat.of(...))`.
4. **Streaming & Error Resilience**:
   - Bridge `EventStream<InteractionSSEStreamEvent>` inside `Flux.defer` with `doFinally(signal -> closeQuietly(eventStream))`, `subscribeOn(ModelSchedulers.streams())`, `publishOn(ModelSchedulers.responses(), 32)`, and `ModelUtils.applyTimeoutAndRetry(..., moduleRetryOn())`.
   - Emit zero-arg `ToolUseBlock` on `StepStop` when a `FunctionCallStep` received no `ArgumentsDelta`.
   - Map `InteractionStatus.REQUIRES_CONTINUATION` to `FinishReasons.MAX_TOKENS` (`"max_tokens"`) with `continuation_token` in metadata; derive `ChatUsage` from authoritative totals without double-counting per-step usage.
   - Translate `GaosBaseException`, `ApiException`, `GenAiIOException`, `ErrorEvent`, and Jackson deserialization exceptions through `InteractionsErrorTranslator` to `GeminiInteractionsModelException`.

## Risks / Trade-offs

- **SDK JSON strictness on missing IDs/status**: Some mock/proxy SSE payloads omit `id`/`status`; unit tests explicitly cover `id: ""` and missing-`id` deserialization error translation.
- **No Mockito in `gemini` module**: Tests use lightweight local subclasses/fakes (`Interactions` / `HttpResponse` / `JSON.getMapper()`), keeping zero test-dependency churn.
