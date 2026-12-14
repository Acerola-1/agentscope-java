# Proposal

## Why

`WebTools.WebSearchTool` in `agentscope-harness` currently hardcodes Tavily (`https://api.tavily.com/search`) and `TAVILY_API_KEY`, with no extension point to plug in domestic or custom search backends without disabling `web_fetch` via `disableWebTools()`. Splitting web search cleanly along AgentScope's module boundaries—defining the minimal pluggable `WebSearchProvider` contract, `ServiceLoader` discovery SPI, and backward-compatible Tavily default in `agentscope-harness`, while placing domestic zero-dependency vendor adapters (Bocha, Volcengine, DeepSeek, Zhipu) in a new `agentscope-extensions-websearch` module—keeps `agentscope-harness` lean while giving both modular and `agentscope` all-in-one users out-of-the-box domestic web search.

## What Changes

- **Pluggable search contract & SPI in `agentscope-harness` (`io.agentscope.harness.agent.tool.search`)**:
  - `WebSearchProvider`: thread-safe `@FunctionalInterface` with `List<WebSearchResult> search(String query, int maxResults)`.
  - `WebSearchResult`: immutable record `(String title, String url, String snippet)` with `null` normalized to `""`.
  - `WebSearchException`: structured runtime exception carrying `ToolErrorKind`, nullable `scope` (`hostScope`), and `retriable` so built-in, extension, and custom providers share `WebTools` error semantics uniformly.
  - `WebSearchProviderFactory`: lightweight `ServiceLoader` SPI (`id()`, `priority()`, `resolve(HttpClient, Function<String, String>)`) enabling extension modules and custom jars to participate in lazy environment-based auto-selection without coupling `agentscope-harness` to vendor implementations.
  - `TavilyWebSearchProvider`: retained in `agentscope-harness` (`TAVILY_API_KEY`, `https://api.tavily.com/search`, `priority = 100`) so `agentscope-harness`-only callers preserve constructor and successful-output compatibility.
- **Backward-compatible `WebTools.WebSearchTool` & `HarnessAgent.Builder` wiring**:
  - Expose `WebTools.sendSearchRequest(...)` (backing the process-wide shared JDK `HttpClient` from issue #3771) so extension providers reuse it without leaking clients on Java 17.
  - Refactor `WebTools.WebSearchTool` to delegate to `WebSearchProvider` via a new `WebSearchTool.withProvider(WebSearchProvider)` factory (keeping existing `WebSearchTool()` and `WebSearchTool(HttpClient)` untouched to avoid source-breaking overload ambiguity on `new WebSearchTool(null)`).
  - Preserve model-side tool name (`web_search`), parameter schema (`query`, `max_results`), `1..10` bounds (default `5`), numbered text output (`1. title\n   url\n   snippet` / `"No results."`), lazy `CONFIGURATION_ERROR` when unconfigured, and untouched `WebTools.WebFetchTool`.
  - Generalize `@Tool(description = ...)` and `WebTools` / `HarnessAgent.Builder` Javadocs to remove hardcoded Tavily-only wording.
  - Add `HarnessAgent.Builder.webSearchProvider(WebSearchProvider)` (nullable to reset to auto-selection, mirroring `webHttpClient(HttpClient)`) and propagate it to local subagents in `HarnessAgentBuilderSupport` (`buildGeneralPurposeFactory` and `buildDeclaredFactory`).
- **New extension module `agentscope-extensions/agentscope-extensions-websearch` (`io.agentscope.extensions.websearch`)**:
  - Zero new third-party Maven/BOM dependencies (uses JDK `HttpClient`, provided `agentscope-harness`, Jackson, SLF4J).
  - Four standalone, thread-safe provider classes with consistent `Provider()`, `Provider(String apiKey)`, and `builder()` APIs, plus `META-INF/services/io.agentscope.harness.agent.tool.search.WebSearchProviderFactory` registrations:
    - `BochaWebSearchProvider` (`priority = 200`, `BOCHA_API_KEY`, `https://api.bocha.cn/v1/web-search`, checks HTTP-200 JSON `code != 200`).
    - `VolcengineWebSearchProvider` (`priority = 300`, `VOLCENGINE_SEARCH_API_KEY`, `https://open.feedcoopapi.com/search_api/web_search`, checks `ResponseMetadata.Error` across `CodeN`/`Code`/`Message` even on HTTP 200).
    - `DeepSeekWebSearchProvider` (`priority = 400`, `DEEPSEEK_SEARCH_API_KEY`, `https://api.deepseek.com/v1/tools/search`, `summary` -> `snippet` with fallback).
    - `ZhipuWebSearchProvider` (`priority = 500`, `ZHIPU_SEARCH_API_KEY` -> `https://open.bigmodel.cn/api/paas/v4/web_search` and `ZAI_SEARCH_API_KEY` -> `https://api.z.ai/api/paas/v4/web_search`, configurable `searchEngine` defaulting to `search_std` on BigModel and `search-prime` on Z.AI, JSON `error.code` mapping including `1113` non-retriable balance errors).
  - Auto-selection strictly uses dedicated search environment variables (`TAVILY_API_KEY`, `BOCHA_API_KEY`, `VOLCENGINE_SEARCH_API_KEY`, `DEEPSEEK_SEARCH_API_KEY`, `ZHIPU_SEARCH_API_KEY`, `ZAI_SEARCH_API_KEY`) and never auto-reads shared LLM chat keys (`DEEPSEEK_API_KEY`, `ZHIPU_API_KEY`, `ZAI_API_KEY`, `VOLCENGINE_API_KEY`).
  - Register `agentscope-extensions-websearch` in `agentscope-extensions/pom.xml`, `agentscope-distribution/agentscope-all/pom.xml` (auto-shaded with `ServicesResourceTransformer`), and `agentscope-distribution/agentscope-bom/pom.xml`, verified by `.github/scripts/check-shade-and-bom-sync.sh`.
- **Tests & Documentation**:
  - Offline `HttpServer`-based unit tests for all 5 providers, `ServiceLoader` discovery & priority tests, `WebToolsTest` regression/delegation tests, real subagent `web_search` execution inheritance tests, and synced `docs/dev/{en,zh}` documentation.

## Capabilities

### New Capabilities

- `pluggable-web-search`: Pluggable `WebSearchProvider` contract and `ServiceLoader`-based `WebSearchProviderFactory` SPI in `agentscope-harness`, `HarnessAgent.Builder.webSearchProvider(...)` injection and subagent inheritance, backward-compatible `TavilyWebSearchProvider`, and domestic search providers (Bocha, Volcengine, DeepSeek, Zhipu) shipped in `agentscope-extensions-websearch`.

### Modified Capabilities

<!-- openspec/specs is empty; no existing capability specs change. -->

## Impact

- **Modified**:
  - `agentscope-harness/src/main/java/io/agentscope/harness/agent/tool/WebTools.java` (expose `sendSearchRequest(...)`, delegate `WebSearchTool` to `WebSearchProvider` + `ServiceLoader` resolver, add `WebSearchTool.withProvider(...)`, keep `WebFetchTool` untouched).
  - `agentscope-harness/src/main/java/io/agentscope/harness/agent/HarnessAgent.java` (`Builder.webSearchProvider(WebSearchProvider)`, `buildInstance` tool registration, Javadoc updates on `disableWebTools()`, `webHttpClient(...)`, `fromAgent(...)`).
  - `agentscope-harness/src/main/java/io/agentscope/harness/agent/HarnessAgentBuilderSupport.java` (capture and forward `webSearchProvider` in `buildGeneralPurposeFactory` and `buildDeclaredFactory`).
  - `agentscope-extensions/pom.xml`, `agentscope-distribution/agentscope-all/pom.xml`, `agentscope-distribution/agentscope-bom/pom.xml` (register `agentscope-extensions-websearch`).
  - `agentscope-harness/src/test/java/io/agentscope/harness/agent/tool/WebToolsTest.java`, `HarnessAgentTest.java`, `HarnessAgentSubagentStreamTest.java`.
  - `docs/dev/en/docs/harness/` and `docs/dev/zh/docs/harness/` (`architecture.md`, `subagent.md`).
- **Added**:
  - In `agentscope-harness` (`io.agentscope.harness.agent.tool.search`): `WebSearchProvider.java`, `WebSearchResult.java`, `WebSearchException.java`, `WebSearchProviderFactory.java`, `TavilyWebSearchProvider.java`, and unit tests. The package-private `WebSearchProviderResolver.java` lives alongside `WebTools` in the parent package.
  - New module `agentscope-extensions/agentscope-extensions-websearch`: `pom.xml`, `BochaWebSearchProvider.java`, `VolcengineWebSearchProvider.java`, `DeepSeekWebSearchProvider.java`, `ZhipuWebSearchProvider.java`, their `WebSearchProviderFactory` classes, package-private `WebSearchHttpSupport.java`, `META-INF/services/io.agentscope.harness.agent.tool.search.WebSearchProviderFactory`, and per-provider + SPI offline unit tests.
- **Unchanged**:
  - `agentscope-core`, `agentscope-dependencies-bom`, `WebTools.WebFetchTool`, existing `WebSearchTool()` / `WebSearchTool(HttpClient)` constructors, `agentscope-examples/agents/agentscope-codingagent/.../WebSearchTool.java`, and model-side `web_search` tool name / parameter schema / output text format.
