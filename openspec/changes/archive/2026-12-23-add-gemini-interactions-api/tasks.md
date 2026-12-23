## M1: Client Factory Extraction & Baseline Verification

- [x] Extract `io.agentscope.extensions.model.gemini.GeminiClientFactory` (`public final class`, `@hidden`) from `GeminiChatModel`
- [x] Delegate `GeminiChatModel` `Client`, `HttpOptions`, and `ClientOptions`/proxy resolution to `GeminiClientFactory` without altering public/protected contracts
- [x] Run baseline `agentscope-extensions-model-gemini` tests (`GeminiChatModelTest`, `GeminiModelProviderTest`) and confirm zero regressions

## M2: Constants, Exceptions, Error Translator, Media Converter

- [x] Add `GeminiInteractionsConstants` (metadata keys, finish reasons, defaults)
- [x] Add `GeminiInteractionsModelException` (`ModelHttpException`-compatible retryability & HTTP/error fields)
- [x] Add `InteractionsErrorTranslator` (`GaosBaseException`, `ApiException`, `GenAiIOException`, `ErrorEvent`, Jackson/deserialization translation, `isRetryable`)
- [x] Add `InteractionsMediaConverter` (`ImageBlock`, `AudioBlock`, `VideoBlock`, `DocumentBlock`, `DataBlock`, URL/Base64 MIME handling, tool subcontent support)
- [x] Add `InteractionsErrorTranslatorTest` and `InteractionsMediaConverterTest` and verify pass

## M3: Request Mapper & Multi-Agent Formatter

- [x] Add `InteractionsRequestMapper` (`store=false`, `automaticContinuation=false`, fail-fast guards on `additionalBodyParams`/connection overrides/unsupported options, `Step` & `Content` mapping, mid-conversation `SYSTEM` -> `UserInputStep`, signed `ThoughtStep` round-trip including summary-less thoughts, `ToolSchema`/`ToolChoice`, `TextResponseFormat`)
- [x] Add `public class InteractionsMultiAgentFormatter`
- [x] Add `InteractionsRequestMapperTest` (including `JSON.getMapper()` serialization check for `TextResponseFormat`) and `InteractionsMultiAgentFormatterTest` and verify pass

## M4: Response Parser & Streaming Assembler

- [x] Add `InteractionsResponseParser` (non-streaming `Interaction` -> `ChatResponse`, usage, `REQUIRES_CONTINUATION` -> `max_tokens`, `ThoughtStep` -> `ThinkingBlock`, `FunctionCallStep` -> `ToolUseBlock`, error status translation)
- [x] Add `InteractionsStreamingAssembler` (all 7 `InteractionSSEEvent` types, zero-arg `FunctionCallStep` emission on `StepStop`, `Usage` double-count guard, `ThinkingBlock` signature+summary metadata accumulation, `ErrorEvent` handling)
- [x] Add `InteractionsResponseParserTest` and `InteractionsStreamingAssemblerTest` (with `EventStream` JSON fixtures) and verify pass

## M5: Model, SPI Provider & Wiring Tests

- [x] Add `GeminiInteractionsChatModel` (`ChatModelBase`, `doStream` with `ModelUtils.applyTimeoutAndRetry(..., moduleRetryOn())`, `Flux.defer` + `doFinally` closing `EventStream`, `ModelSchedulers.streams()` / `responses()`)
- [x] Add `GeminiInteractionsModelProvider` (`providerId = "gemini-interactions"`) and register in `META-INF/services/io.agentscope.core.model.spi.ModelProvider`
- [x] Add `GeminiInteractionsChatModelTest` and `GeminiInteractionsModelProviderTest` and verify pass alongside `GeminiChatModelTest` and `GeminiModelProviderTest`

## M6: Cross-Turn Verification, Formatting & Final Report

- [x] Add `InteractionsCrossTurnTest` (`ReasoningContext` streaming vs non-streaming equivalence, multi-thought signature + parallel/zero-arg tool round-trip, `includeThoughts=false` signature-only round-trip, `InteractionsMultiAgentFormatter` round-trip, structured output + tools)
- [x] Run `spotless:apply`, `spotless:check`, and full module test suite (`agentscope-extensions-model-gemini` + `agentscope-gemini-spring-boot-starter`)
- [x] Update `[x]` status in both `openspec/changes/add-gemini-interactions-api/tasks.md` and `/Users/acerola/agentscope-3/docs/gemini-interactions/tasks.md`
- [x] Write `/Users/acerola/agentscope-3/docs/gemini-interactions/validation-report.md` with exact verification counts, changed files, and live-API gaps
