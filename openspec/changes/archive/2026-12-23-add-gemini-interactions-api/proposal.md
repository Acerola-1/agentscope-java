# Change: Add Gemini Interactions API Adapter (Stateless Slice 1)

## Why

AgentScope Java currently integrates Gemini only through `generateContent` (`GeminiChatModel`). Google's Gemini Interactions API (beta 2025-12-11, default Gemini API surface as of 2026-06, GA) is bundled in `google-genai` 2.6.0 (`com.google.genai.Client.interactions` and `com.google.genai.gaos.*`), which is already locked in `agentscope-dependencies-bom/pom.xml`.

Providing an independent stateless adapter in this slice lets callers opt into the Interactions API with zero new third-party dependencies, zero POM/BOM churn, and zero regression risk to existing `GeminiChatModel` and `gemini:` SPI users.

## What Changes

- Extract `GeminiClientFactory` (`io.agentscope.extensions.model.gemini.GeminiClientFactory`, internal `@hidden`) from `GeminiChatModel` so both `GeminiChatModel` and the new adapter share exact Google `Client`, proxy, HTTP, Vertex AI, and credentials initialization without altering `GeminiChatModel` or `GeminiModelProvider` contracts.
- Add a stateless Interactions API implementation inside `agentscope-extensions-model-gemini` under `io.agentscope.extensions.model.gemini.interactions`:
  - `GeminiInteractionsChatModel` (`ChatModelBase` subclass) hardcoding `store=false` and `automaticContinuation=false` (`CreateInteractionRequest.builder().body(...).automaticContinuation(false).build()`).
  - `GeminiInteractionsModelProvider` registered in `META-INF/services/io.agentscope.core.model.spi.ModelProvider` under independent prefix `gemini-interactions:` (`providerId = "gemini-interactions"`).
  - Full request/response/streaming/formatter/media/error pipeline: `InteractionsRequestMapper`, `InteractionsMultiAgentFormatter`, `InteractionsMediaConverter`, `InteractionsResponseParser`, `InteractionsStreamingAssembler`, `InteractionsErrorTranslator`, `GeminiInteractionsModelException`, `GeminiInteractionsConstants`.
  - Fail-fast rejection of all `additionalBodyParams` (including `store` and `previous_interaction_id`), unsupported `GenerateOptions`, and per-request connection overrides (`baseUrl`, `apiKey`, `httpOptions`, `clientOptions`, `credentials`, `project`, `location`, `vertexAI`).
- Add comprehensive unit, serialization, SSE assembly, error translation, provider SPI, and cross-turn regression tests using `JSON.getMapper()` fixtures and fake/stubbed `Client`/`Interactions` transports.

## Non-Goals (Explicitly Deferred Beyond Slice 1)

- Stateful conversations (`store=true`, `previousInteractionId`), `automaticContinuation=true` multi-hop decode assembly.
- Server-side/built-in tools (`GoogleSearch`, `CodeExecution`, `URLContext`, `FileSearch`, `GoogleMaps`, remote `MCPServer`, `ToolSearch`) and `ToolSearchMode.DEFERRED`/`CLIENT`.
- Agent/background mode, webhooks, environments, Live API.
- `agentscope-gemini-spring-boot-starter` configuration changes and `docs/dev/{en,zh}` user documentation updates.

## Impact

- **Modified**: `GeminiChatModel.java` (delegates client construction to `GeminiClientFactory`), `META-INF/services/io.agentscope.core.model.spi.ModelProvider` (appends `GeminiInteractionsModelProvider`).
- **Added**: `GeminiClientFactory.java`, `io.agentscope.extensions.model.gemini.interactions.*` main sources and unit tests.
- **Unchanged**: `pom.xml`, BOM, `agentscope-distribution`, `GeminiChatModel` / `GeminiModelProvider` public APIs, `agentscope-gemini-spring-boot-starter`, `docs/`.
