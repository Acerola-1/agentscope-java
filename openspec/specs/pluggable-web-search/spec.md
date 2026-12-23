# pluggable-web-search Specification

## Purpose
Defines the pluggable `WebSearchProvider` contract and `ServiceLoader` discovery SPI in `agentscope-harness`, `HarnessAgent.Builder` injection and subagent inheritance, backward-compatible Tavily support, and domestic search providers (Bocha, Volcengine, DeepSeek, Zhipu) in `agentscope-extensions-websearch` while preserving the `web_search` tool schema, output format, and `ToolErrorKind` error semantics.

## Requirements

### Requirement: Pluggable WebSearchProvider contract and preserved web_search tool schema
The system SHALL expose a thread-safe `@FunctionalInterface` `WebSearchProvider` in `io.agentscope.harness.agent.tool.search` returning normalized `(title, url, snippet)` `WebSearchResult` records for `(query, maxResults)`, and `WebTools.WebSearchTool` SHALL delegate to it without changing the `web_search` tool name, `(query, max_results)` parameter schema, default/max result bounds (`5`/`10`), numbered text output format, or existing `WebSearchTool()` / `WebSearchTool(HttpClient)` constructor signatures.

#### Scenario: Custom provider supplies normalized results
- **WHEN** `web_search` is invoked with `WebSearchTool.withProvider(provider)` returning results
- **THEN** the tool returns `SUCCESS` formatted as numbered `title`, `url`, and `snippet` entries matching the existing layout

#### Scenario: Defensive handling of null, empty, or oversized custom results
- **WHEN** a custom `WebSearchProvider` returns `null`, an empty list, a list containing `null` elements, or more items than `max_results`
- **THEN** `null` or empty lists return `SUCCESS` with `"No results."`, `null` entries are skipped, and rendered output is capped to the effective `limit` (`1..10`, default `5`)

#### Scenario: Tool schema and existing constructor source compatibility remain unchanged
- **WHEN** `web_search` is registered in a `Toolkit` and callers invoke `new WebTools.WebSearchTool(null)`
- **THEN** the schema exposes name `web_search` with required `query` and optional `max_results`, `web_fetch` remains unchanged, and `new WebTools.WebSearchTool(null)` compiles unambiguously and throws `NullPointerException`

#### Scenario: Blank query fails validation before provider execution
- **WHEN** `web_search` is called with a null or blank `query`
- **THEN** it returns `INVALID_ARGUMENT` without invoking the provider

### Requirement: Explicit builder injection and subagent inheritance
`HarnessAgent.Builder` SHALL provide `webSearchProvider(WebSearchProvider)` alongside `webHttpClient(HttpClient)` (accepting `null` to reset to auto-selection), and local subagent factories SHALL inherit the configured provider unless web tools are disabled via `disableWebTools()`.

#### Scenario: Builder injects custom WebSearchProvider
- **WHEN** a `HarnessAgent` is built with `webSearchProvider(provider)` and `disableWebTools()` is not called
- **THEN** invoking `web_search` delegates execution to that provider

#### Scenario: Subagents inherit and execute parent webSearchProvider
- **WHEN** a `HarnessAgent` configured with `webSearchProvider(provider)` spawns a local `general-purpose` or declared subagent that executes `web_search`
- **THEN** the subagent's `web_search` tool invokes the inherited provider

#### Scenario: Unset provider uses builder webHttpClient for auto-selection
- **WHEN** `webSearchProvider` is unset (or reset to `null`) and `webHttpClient(customClient)` is configured
- **THEN** the auto-selected provider discovered via `WebSearchProviderFactory` executes HTTP requests using `customClient`

### Requirement: ServiceLoader SPI discovery and dedicated environment key auto-selection
`agentscope-harness` SHALL define a `WebSearchProviderFactory` SPI (`id()`, `priority()`, `resolve(HttpClient, Function<String, String>)`) discovered lazily via `ServiceLoader` (skipping broken provider declarations safely) alongside the built-in Tavily factory (`priority = 100`). When no explicit `WebSearchProvider` is injected, `web_search` SHALL select the lowest-priority-value factory whose dedicated search environment key is configured (`TAVILY_API_KEY` [100] -> `BOCHA_API_KEY` [200] -> `VOLCENGINE_SEARCH_API_KEY` [300] -> `DEEPSEEK_SEARCH_API_KEY` [400] -> `ZHIPU_SEARCH_API_KEY` / `ZAI_SEARCH_API_KEY` [500] when `agentscope-extensions-websearch` is on the classpath), and SHALL return `CONFIGURATION_ERROR` when none match.

#### Scenario: Priority order selects highest-priority configured factory
- **WHEN** `agentscope-extensions-websearch` is on the classpath and multiple dedicated search keys are set
- **THEN** auto-selection chooses the configured provider with the lowest `priority()` value (breaking ties by `id()`), preferring `TAVILY_API_KEY` first and falling through Bocha -> Volcengine -> DeepSeek -> Zhipu

#### Scenario: Harness-only classpath preserves Tavily default without extension module
- **WHEN** `agentscope-extensions-websearch` is absent from the classpath and `TAVILY_API_KEY` is set
- **THEN** `web_search` resolves `TavilyWebSearchProvider` automatically

#### Scenario: Shared LLM keys do not trigger auto-selection
- **WHEN** only shared LLM keys (`DEEPSEEK_API_KEY`, `ZHIPU_API_KEY`, `ZAI_API_KEY`, `VOLCENGINE_API_KEY`) are set and all dedicated search keys are unset
- **THEN** `web_search` returns `ToolResultState.ERROR` with `ToolErrorKind.CONFIGURATION_ERROR` and null scope

#### Scenario: Explicitly constructed provider with missing key fails with CONFIGURATION_ERROR
- **WHEN** an explicitly constructed built-in or extension provider has no key configured at call time
- **THEN** invoking `web_search` returns `ToolResultState.ERROR` with `ToolErrorKind.CONFIGURATION_ERROR`

### Requirement: Tavily built-in search provider in agentscope-harness
`TavilyWebSearchProvider` SHALL send `POST` requests to `https://api.tavily.com/search` (configurable via `builder().endpoint(...)`) with Bearer `TAVILY_API_KEY` and `{"query", "max_results", "search_depth": "basic"}` (clamping `max_results` to `1..20`, defaulting `<= 0` to `5`), mapping `results[].{title, url, content}` to normalized results.

#### Scenario: Tavily request, count clamping, and response mapping
- **WHEN** `TavilyWebSearchProvider` executes `search("agentscope", 30)`
- **THEN** it posts JSON with `"max_results": 20` and `Authorization: Bearer <key>`, and maps `content` to `snippet`

### Requirement: Bocha search provider in agentscope-extensions-websearch
`BochaWebSearchProvider` SHALL send `POST` requests to `https://api.bochaai.com/v1/web-search` with Bearer `BOCHA_API_KEY` and `{"query", "summary": true, "count", "freshness": "noLimit"}` (clamping `count` to `1..50`), inspecting top-level JSON `code` even on HTTP 200 and mapping `data.webPages.value[].{name, url, summary/snippet}` to normalized results.

#### Scenario: Bocha webPages mapping with summary fallback
- **WHEN** Bocha returns HTTP 200 with `"code": 200` and `data.webPages.value[]` entries containing `name`, `url`, `summary`, and `snippet`
- **THEN** `BochaWebSearchProvider` maps `name` to `title` and uses `summary` when non-blank, otherwise `snippet`

#### Scenario: Bocha HTTP 200 business error surfaces as ToolErrorKind error
- **WHEN** Bocha returns HTTP 200 with a non-200 JSON `code` (e.g. `429` rate limit, `400` bad param, or `401`/`402` auth/quota)
- **THEN** `BochaWebSearchProvider` throws `WebSearchException` mapped to `RATE_LIMITED`, `INVALID_ARGUMENT`, or non-retriable `UPSTREAM_ERROR` rather than returning `"No results."`

### Requirement: Volcengine search provider in agentscope-extensions-websearch
`VolcengineWebSearchProvider` SHALL send `POST` requests to `https://open.feedcoopapi.com/search_api/web_search` with Bearer `VOLCENGINE_SEARCH_API_KEY` and `{"Query", "SearchType": "web", "Count", "NeedSummary": true}` (clamping `Count` to `1..50`), inspecting `ResponseMetadata.Error` (`CodeN`, `Code`, `Message`) even on HTTP 200, and mapping `Result.WebResults[].{Title, Url, Summary/Snippet}` to normalized results.

#### Scenario: Volcengine WebResults mapping ignores absent or empty Error object
- **WHEN** Volcengine returns HTTP 200 with `ResponseMetadata.Error` absent, `null`, or empty (`{"Code": "", "Message": ""}`) and `Result.WebResults[]`
- **THEN** `VolcengineWebSearchProvider` maps `Title`, `Url`, and `Summary` (fallback `Snippet`) to normalized results

#### Scenario: Volcengine HTTP 200 business error surfaces as ToolErrorKind error
- **WHEN** Volcengine returns HTTP 200 with populated `ResponseMetadata.Error` using either numeric `CodeN` or string/numeric `Code` (e.g. `10403` / `"InvalidAuthorization"` or `700429` / rate limit)
- **THEN** `VolcengineWebSearchProvider` throws `WebSearchException` mapped to `RATE_LIMITED` (`retriable = true`) for rate-limit codes or `UPSTREAM_ERROR`/`INVALID_ARGUMENT` (`retriable = false`) rather than returning `"No results."`

### Requirement: DeepSeek search provider in agentscope-extensions-websearch
`DeepSeekWebSearchProvider` SHALL send `POST` requests to `https://api.deepseek.com/v1/tools/search` with Bearer `DEEPSEEK_SEARCH_API_KEY` and `{"query", "count", "need_content": false}` (clamping `count` to `1..50`), mapping `results[].summary` (falling back to `snippet`) to normalized `snippet`.

#### Scenario: DeepSeek summary maps to snippet
- **WHEN** DeepSeek returns `results[]` entries containing `title`, `url`, and `summary`
- **THEN** `DeepSeekWebSearchProvider` maps `summary` to normalized `snippet`, falling back to `snippet` when `summary` is blank

#### Scenario: DeepSeek HTTP 400/422 maps to INVALID_ARGUMENT
- **WHEN** DeepSeek returns HTTP 400 or 422 (e.g. query exceeds 128 characters)
- **THEN** `DeepSeekWebSearchProvider` throws `WebSearchException` with `ToolErrorKind.INVALID_ARGUMENT`, `hostScope`, and `retriable = false`

### Requirement: Zhipu search provider in agentscope-extensions-websearch with regional routing
`ZhipuWebSearchProvider` SHALL send `POST` requests directly via JDK `HttpClient` to `https://open.bigmodel.cn/api/paas/v4/web_search` (for `ZHIPU_SEARCH_API_KEY` / default) or `https://api.z.ai/api/paas/v4/web_search` (when auto-resolved from `ZAI_SEARCH_API_KEY` or configured via `builder().endpoint(...)`), with Bearer auth, `search_query`, `search_engine` (default `search_std`, configurable e.g. `search_pro`), and `count` (`1..50`), mapping `search_result[].{title, link, content}` to `(title, url, snippet)`.

#### Scenario: Zhipu configurable engine and response mapping
- **WHEN** `ZhipuWebSearchProvider` is configured with `search_pro` and receives `search_result[]`
- **THEN** the request carries `"search_engine": "search_pro"` and maps `link` to `url` and `content` to `snippet`

#### Scenario: Zhipu regional env key selects matching endpoint
- **WHEN** `ZHIPU_SEARCH_API_KEY` is unset and `ZAI_SEARCH_API_KEY` is set during auto-selection
- **THEN** the Zhipu factory resolves `ZhipuWebSearchProvider` targeting `https://api.z.ai/api/paas/v4/web_search` rather than `open.bigmodel.cn`

#### Scenario: Zhipu error.code classification distinguishes balance vs rate limit
- **WHEN** Zhipu returns JSON `{"error": {"code": "1113", ...}}` (even with HTTP 429) vs `"1302"`/`"1305"`/`"1308"`/`"1310"` vs `"1210"`/`"1213"`/`"1214"`
- **THEN** `"1113"` maps to `UPSTREAM_ERROR` (`retriable = false`), `"1302"`/`"1305"`/`"1308"`/`"1310"` map to `RATE_LIMITED` (`retriable = true`), and `"1210"`/`"1213"`/`"1214"` map to `INVALID_ARGUMENT` (`retriable = false`)

### Requirement: Consistent HTTP status, transport error, and security semantics across all providers
All built-in and extension providers SHALL classify HTTP and transport failures uniformly via `WebSearchException`:
- HTTP `429` -> `RATE_LIMITED` (`retriable = true`, unless overridden by a non-retriable provider business code such as Zhipu `1113`)
- HTTP `408` / `504` -> `TIMEOUT` (`retriable = true`)
- HTTP `400` / `422` -> `INVALID_ARGUMENT` (`retriable = false`)
- Other `4xx` (`401`, `402`, `403`, `404`, ...) -> `UPSTREAM_ERROR` (`retriable = false`)
- `5xx` (except `504`) -> `UPSTREAM_ERROR` (`retriable = true`)
- `HttpTimeoutException` -> `TIMEOUT` (`retriable = true`); `JsonProcessingException` -> `UPSTREAM_ERROR` (`retriable = false`); other `IOException` -> `UPSTREAM_ERROR` (`retriable = true`); `InterruptedException` -> restore interrupt flag and `INTERNAL_ERROR` (`retriable = false`)

All error messages SHALL carry `hostScope`, SHALL truncate upstream error bodies (e.g. <= 400 chars), SHALL strip API key whitespace before constructing `Authorization` headers, and SHALL NEVER include API keys or `Authorization` headers in error messages or logs.

#### Scenario: Upstream HTTP 429 and timeout map consistently
- **WHEN** a provider receives HTTP 429 or hits `HttpTimeoutException`
- **THEN** `web_search` returns `ToolResultState.ERROR` with `RATE_LIMITED` or `TIMEOUT`, matching `hostScope`, and `retriable = true`
