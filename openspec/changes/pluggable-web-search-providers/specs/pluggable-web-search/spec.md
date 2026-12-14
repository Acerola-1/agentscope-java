# Spec Delta

## Purpose

Defines the pluggable `WebSearchProvider` contract and `ServiceLoader` discovery SPI in `agentscope-harness`, `HarnessAgent.Builder` injection and subagent inheritance, backward-compatible Tavily support, and domestic search providers (Bocha, Volcengine, DeepSeek, Zhipu) in `agentscope-extensions-websearch` while preserving the `web_search` tool schema, output format, and structured error metadata.

## ADDED Requirements

### Requirement: Pluggable WebSearchProvider contract and preserved web_search tool schema
The system SHALL preserve the web_search schema, constructors and successful output while delegating to a thread-safe WebSearchProvider returning normalized WebSearchResult records. Default and maximum tool limits are 5 and 10.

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
Harness SHALL discover WebSearchProviderFactory implementations lazily via ServiceLoader, skip broken declarations and select the lowest priority with dedicated credentials. The priority order is Tavily (100), Bocha (200), Volcengine (300), DeepSeek (400), Zhipu or Z.AI (500). Missing credentials SHALL produce CONFIGURATION_ERROR.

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
`BochaWebSearchProvider` SHALL send `POST` requests to `https://api.bocha.cn/v1/web-search` with Bearer `BOCHA_API_KEY` and `{"query", "summary": true, "count", "freshness": "noLimit"}` (clamping `count` to `1..50`), inspecting top-level JSON `code` even on HTTP 200 and mapping `data.webPages.value[].{name, url, summary/snippet}` to normalized results.

#### Scenario: Bocha webPages mapping with summary fallback
- **WHEN** Bocha returns HTTP 200 with `"code": 200` and `data.webPages.value[]` entries containing `name`, `url`, `summary`, and `snippet`
- **THEN** `BochaWebSearchProvider` maps `name` to `title` and uses `summary` when non-blank, otherwise `snippet`

#### Scenario: Bocha HTTP 200 business error surfaces as ToolErrorKind error
- **WHEN** Bocha returns HTTP 200 with a non-200 JSON `code` (e.g. `429` rate limit, `400` bad param, or `401`/`402` auth/quota)
- **THEN** `BochaWebSearchProvider` throws `WebSearchException` mapped to `RATE_LIMITED`, `INVALID_ARGUMENT`, or non-retriable `UPSTREAM_ERROR` rather than returning `"No results."`

### Requirement: Volcengine search provider in agentscope-extensions-websearch
`VolcengineWebSearchProvider` SHALL send `POST` requests to `https://open.feedcoopapi.com/search_api/web_search` with Bearer `VOLCENGINE_SEARCH_API_KEY` and `{"Query", "SearchType": "web", "Count"}` (clamping `Count` to `1..50`), inspecting `ResponseMetadata.Error` (`CodeN`, `Code`, `Message`) even on HTTP 200, and mapping `Result.WebResults[].{Title, Url, Summary/Snippet}` to normalized results.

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
The provider SHALL POST search_query, search_engine and count (1..50) with Bearer auth to BigModel or Z.AI. Default engines are search_std and search-prime respectively. An explicit engine takes precedence. Map search_result title, link and content to title, URL and snippet.

#### Scenario: Zhipu configurable engine and response mapping
- **WHEN** `ZhipuWebSearchProvider` is configured with `search_pro` and receives `search_result[]`
- **THEN** the request carries `"search_engine": "search_pro"` and maps `link` to `url` and `content` to `snippet`

#### Scenario: Zhipu regional env key selects matching endpoint
- **WHEN** `ZHIPU_SEARCH_API_KEY` is unset and `ZAI_SEARCH_API_KEY` is set during auto-selection
- **THEN** the Zhipu factory resolves `ZhipuWebSearchProvider` targeting `https://api.z.ai/api/paas/v4/web_search` rather than `open.bigmodel.cn`

#### Scenario: Explicit international endpoint without an explicit credential
- **WHEN** a builder targets api.z.ai and both regional environment keys are configured
- **THEN** send only ZAI_SEARCH_API_KEY and honor the explicitly configured engine

#### Scenario: Zhipu error.code classification distinguishes balance vs rate limit
- **WHEN** Zhipu returns JSON `{"error": {"code": "1113", ...}}` (even with HTTP 429) vs `"1302"`/`"1305"` vs `"1210"`/`"1213"`/`"1214"`
- **THEN** `"1113"` maps to `UPSTREAM_ERROR` (`retriable = false`), `"1302"`/`"1305"` map to `RATE_LIMITED` (`retriable = true`), and `"1210"`/`"1213"`/`"1214"` map to `INVALID_ARGUMENT` (`retriable = false`)

### Requirement: Consistent HTTP status, transport error, and security semantics across all providers
Providers SHALL classify HTTP 429 as retryable RATE_LIMITED, 408/504 as retryable TIMEOUT, 400/422 as INVALID_ARGUMENT, other 4xx as non-retryable UPSTREAM_ERROR and remaining 5xx as retryable UPSTREAM_ERROR. Known business codes take precedence. Tavily previously classified 400/422 as UPSTREAM_ERROR.

#### Scenario: Upstream HTTP 429 and timeout map consistently
- **WHEN** a provider receives HTTP 429 without a specific business code or hits `HttpTimeoutException`
- **THEN** `web_search` returns `ToolResultState.ERROR` with `RATE_LIMITED` or `TIMEOUT`, matching `hostScope`, and `retriable = true`

#### Scenario: Transport failures
- **WHEN** a request times out, parsing fails, transport I/O fails, or execution is interrupted
- **THEN** return retryable TIMEOUT, non-retryable UPSTREAM_ERROR, retryable UPSTREAM_ERROR or non-retryable INTERNAL_ERROR respectively, restoring the interrupt flag on interruption and including the host for request failures

### Requirement: Search boundary safety
Providers SHALL strip surrounding key whitespace, protect credentials and cap single-line upstream error excerpts at 400 characters. The shared HTTP client SHALL remain owned by Harness.

#### Scenario: Invalid credential
- **WHEN** a key has an embedded line break or illegal header character
- **THEN** report CONFIGURATION_ERROR without sending a request or exposing credentials or Authorization in errors, causes or logs

#### Scenario: Broken service declarations
- **WHEN** an invalid declaration appears before, among or after valid factories
- **THEN** discover every valid factory without looping

#### Scenario: Regional routing and quota
- **WHEN** Z.AI is selected
- **THEN** use api.z.ai with search-prime unless overridden and mark 1308/1310 as non-retryable RATE_LIMITED

#### Scenario: Volcengine numeric business codes
- **WHEN** CodeN or Code contains 10400/10402 or 10500/10501
- **THEN** classify as INVALID_ARGUMENT or retryable UPSTREAM_ERROR respectively

#### Scenario: Invalid result envelope
- **WHEN** a successful HTTP response has missing or invalid results, an unrecognized Bocha error code or only unusable entries
- **THEN** report UPSTREAM_ERROR, preserve legitimate empty arrays and skip malformed rows before counting valid results
