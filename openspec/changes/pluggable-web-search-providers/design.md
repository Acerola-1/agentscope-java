# Design

## Context

See `proposal.md` for motivation and scope. Currently:
- `WebTools.WebSearchTool` (`agentscope-harness/src/main/java/io/agentscope/harness/agent/tool/WebTools.java`) owns `SHARED_DEFAULT_CLIENT` (shared across agent builds to prevent Java 17 `HttpClient` leaks per #3771), `statusKind`, `statusRetriable`, `requestError`, `hostScope`, and hardcoded Tavily HTTP calls.
- `HarnessAgent.Builder` (`disableWebTools`, `webHttpClient`) registers `WebFetchTool` and `WebSearchTool` in `buildInstance`, and `HarnessAgentBuilderSupport` (`buildGeneralPurposeFactory`, `buildDeclaredFactory`) forwards `disableWebTools` and `webHttpClient` to local subagents.
- Per `AGENTS.md` §3 Boundaries, reusable Harness abstractions belong in `agentscope-harness`, while vendor-specific integrations belong in `agentscope-extensions`. All non-framework `agentscope-extensions-*` modules are shaded into `agentscope-distribution/agentscope-all` (with `ServicesResourceTransformer` already enabled at `agentscope-distribution/agentscope-all/pom.xml`) and listed in `agentscope-distribution/agentscope-bom`, verified by `.github/scripts/check-shade-and-bom-sync.sh`.
- Existing tests (`WebToolsTest`, `HarnessAgentTest`, `HarnessAgentSubagentStreamTest`) assert `new WebTools.WebSearchTool(null)` throws `NullPointerException`, lazy `CONFIGURATION_ERROR` when no key is set, registration of `web_search` without keys present, and subagent inheritance.

## Goals / Non-Goals

**Goals:**
- Separate the pluggable search contract (`agentscope-harness`) from domestic vendor integrations (`agentscope-extensions-websearch`), matching AgentScope's existing extension architecture (`agentscope-extensions-model`, `agentscope-extensions-channel`, `agentscope-extensions-sandbox`).
- Provide a minimal, thread-safe `@FunctionalInterface` `WebSearchProvider` and lightweight `ServiceLoader` `WebSearchProviderFactory` SPI (mirroring `ModelProvider` / `ModelRegistry`) so `agentscope` all-in-one users and `agentscope-extensions-websearch` users get zero-code env auto-selection while `agentscope-harness`-only users retain backward-compatible Tavily support.
- Ship 4 domestic providers (Bocha, Volcengine, DeepSeek, Zhipu) in a single zero-extra-dependency extension module (`agentscope-extensions-websearch`) using JDK `HttpClient` (reusing `WebTools.sendSearchRequest(...)`) and Jackson.
- Keep `WebSearchTool` source-compatible for existing callers and tests.

**Non-Goals:**
- Splitting 4 tiny zero-dependency JDK-`HttpClient` providers into 4 separate Maven modules (follow `agentscope-extensions-model-openai`, which groups zero-extra-SDK OpenAI-compatible vendors in one module; future providers requiring heavy vendor SDKs can get their own extension modules).
- Adding third-party HTTP SDKs such as `ai.z.openapi:zai-sdk` (avoids OkHttp3/Retrofit2/java-jwt dependencies and keeps `webHttpClient` reuse intact).
- Using Volcengine IAM AK/SK HMAC-SHA256 signing (`mercury.volcengineapi.com`) or LLM-coupled Responses API (`ark.cn-beijing.volces.com/api/v3/responses`).
- Auto-reading shared LLM chat keys (`DEEPSEEK_API_KEY`, `ZHIPU_API_KEY`, `ZAI_API_KEY`, `VOLCENGINE_API_KEY`) during provider auto-selection.
- Modifying `WebTools.WebFetchTool`, `agentscope-core`, `agentscope-dependencies-bom`, or `agentscope-examples/agents/agentscope-codingagent/.../WebSearchTool.java`.

## Decisions

### 1. Module split: contract + SPI + Tavily in `agentscope-harness`; domestic vendors in `agentscope-extensions-websearch`
- **`agentscope-harness`** (`io.agentscope.harness.agent.tool.search`):
  - `WebSearchProvider` (`@FunctionalInterface`): `List<WebSearchResult> search(String query, int maxResults)`. Javadoc explicitly requires implementations to be **thread-safe and stateless** across concurrent calls (shared across `HarnessAgent.Builder` reuses, subagents, and `Toolkit` parallel tool execution).
  - `WebSearchResult`: `public record WebSearchResult(String title, String url, String snippet)` with compact constructor normalizing `null` -> `""`.
  - `WebSearchException extends RuntimeException`: carries non-null `ToolErrorKind`, nullable `String scope`, `boolean retriable`, message, and optional cause, with clear static factory methods (`configurationError`, `invalidArgument`, `rateLimited`, `timeout`, `upstreamError`, `internalError`).
  - `WebSearchProviderFactory`: minimal `ServiceLoader` SPI:
    - `String id()`
    - `int priority()` (lower value = higher priority; ties broken by `id()`)
    - `Optional<WebSearchProvider> resolve(HttpClient client, Function<String, String> envLookup)`
  - `TavilyWebSearchProvider`: retained in `agentscope-harness` (`priority = 100`, `TAVILY_API_KEY`) so `agentscope-harness`-only deployments never lose existing Tavily behavior.
  - Package-private `WebSearchProviderResolver` in the WebTools package: discovers `WebSearchProviderFactory` via `ServiceLoader.load(WebSearchProviderFactory.class)` (skipping broken provider declarations via the direct ServiceLoader iterator + `ServiceConfigurationError` catch, mirroring `ModelRegistry`), merges with built-in Tavily factory (deduplicated by `id()`), sorts by `(priority, id)`, and lazily resolves at `webSearch(...)` execution time.
- **`agentscope-extensions/agentscope-extensions-websearch`** (`io.agentscope.extensions.websearch`):
  - Depends on `agentscope-harness` (`<scope>provided</scope><optional>true</optional>`), `jackson-databind` (`provided`), `slf4j-api` (`provided`) — zero new external dependencies.
  - Contains `BochaWebSearchProvider`, `VolcengineWebSearchProvider`, `DeepSeekWebSearchProvider`, `ZhipuWebSearchProvider`, their `WebSearchProviderFactory` implementations registered in `META-INF/services/io.agentscope.harness.agent.tool.search.WebSearchProviderFactory`, and one package-private `WebSearchHttpSupport`.
  - Registered in `agentscope-extensions/pom.xml`, `agentscope-distribution/agentscope-all/pom.xml`, and `agentscope-distribution/agentscope-bom/pom.xml`. Because `agentscope-all` uses `ServicesResourceTransformer`, `io.agentscope:agentscope` users get automatic discovery out of the box.

### 2. Zero-ambiguity constructors & consistent `Builder` API
- **`WebTools.WebSearchTool`**:
  - Keep existing `public WebSearchTool()` and `public WebSearchTool(HttpClient client)` untouched. Do **NOT** add a second single-argument constructor `WebSearchTool(WebSearchProvider)` because `new WebTools.WebSearchTool(null)` (including `WebToolsTest.java:246`) would fail to compile due to overload ambiguity.
  - Add `public static WebSearchTool withProvider(WebSearchProvider provider)` (rejecting `null` with `Objects.requireNonNull`), plus package-private constructors accepting `(HttpClient, Function<String, String> envLookup, List<WebSearchProviderFactory> factories)` for deterministic offline testing.
  - Expose `WebTools.sendSearchRequest(...)` so extensions can use the shared client without a public getter.
- **All 5 providers** (`Tavily`, `Bocha`, `Volcengine`, `DeepSeek`, `Zhipu`):
  - `public XxxWebSearchProvider()` — uses `WebTools.sendSearchRequest(...)`, default endpoint, `30s` timeout, lazy `System::getenv`.
  - `public XxxWebSearchProvider(String apiKey)` — explicit key, `WebTools.sendSearchRequest(...)`, default endpoint, `30s` timeout.
  - `public static Builder builder()` — supports `.apiKey(String)`, `.httpClient(HttpClient)`, `.endpoint(String)`, `.requestTimeout(Duration)`, provider-specific options (`searchDepth` on Tavily, `freshness` on Bocha, `searchEngine` on Zhipu), and package-private `.envLookup(Function<String, String>)` for deterministic tests.
  - Avoids single-arg `(HttpClient)` vs `(String)` ambiguity and error-prone positional `(String, String)` overloads, while letting enterprise users override proxy `HttpClient` or internal gateway `endpoint` cleanly.
  - Validates `endpoint` (`http://` or `https://` URI) and positive `requestTimeout` at build time.

### 3. Shared HTTP/JSON/Error hygiene without inheritance hierarchy
- Use a `static final ObjectMapper` (thread-safe; avoids allocating a new `ObjectMapper` per `HarnessAgent.build()`).
- In `WebSearchHttpSupport` (and `TavilyWebSearchProvider` helper in `agentscope-harness`):
  - Strip API key whitespace (`apiKey.strip()`) before building `"Authorization: Bearer " + key` so trailing newlines in env/vault secrets do not throw `IllegalArgumentException` from JDK `HttpRequest`.
  - Never include API keys or `Authorization` headers in exception messages or logs.
  - Truncate upstream error response snippets (max 400 chars, single-line normalized) before embedding into error messages so HTML 502 pages cannot bloat model context.
  - Restore `Thread.currentThread().interrupt()` immediately upon catching `InterruptedException` before throwing `WebSearchException(INTERNAL_ERROR, ...)`.
  - Uniform HTTP status mapping: `429` -> `RATE_LIMITED` (`retriable = true`), `408`/`504` -> `TIMEOUT` (`retriable = true`), `400`/`422` -> `INVALID_ARGUMENT` (`retriable = false`), other `4xx` -> `UPSTREAM_ERROR` (`retriable = false`), `5xx` -> `UPSTREAM_ERROR` (`retriable = true`).
  - Keep `requestTimeout` configurable via `Builder` (default `Duration.ofSeconds(30)`) so offline `HttpServer` timeout tests run in ~100ms instead of blocking for 30s.
  - Note: `WebTools.WebFetchTool` remains untouched (keeps its existing `statusKind` behavior, e.g., HTTP 404 -> `UPSTREAM_ERROR`).

### 4. Provider-specific API contracts and traps
- **Tavily (`agentscope-harness`)**: `POST https://api.tavily.com/search`, `{"query", "max_results", "search_depth": "basic"}`, clamps `max_results` to **`1..20`** (Tavily API limit), maps `results[].{title, url, content -> snippet}`.
- **Bocha (`agentscope-extensions-websearch`)**: `POST https://api.bocha.cn/v1/web-search`, `{"query", "summary": true, "count", "freshness": "noLimit"}`, clamps `count` to `1..50`. Inspects top-level JSON `code` even on HTTP 200: if present and `!= 200`, maps `429` -> `RATE_LIMITED`, `400`/`422` -> `INVALID_ARGUMENT`, `>= 500` -> retriable `UPSTREAM_ERROR`, else non-retriable `UPSTREAM_ERROR`. Maps `data.webPages.value[].{name -> title, url, non-blank summary else snippet -> snippet}`.
- **Volcengine (`agentscope-extensions-websearch`)**: `POST https://open.feedcoopapi.com/search_api/web_search` (SearchInfinity / Doubao standalone search endpoint), `{"Query", "SearchType": "web", "Count"}`, clamps `Count` to `1..50`. **CRITICAL**: inspects `ResponseMetadata.Error` even on HTTP 200 across `CodeN` (numeric), `Code` (string or numeric), and `Message`. Treats missing/`null`/all-empty `Error` (`{"Code": "", "Message": ""}`) as success. Maps `CodeN == 700429` or `"700429"` or rate-limit/throttling code/message -> `RATE_LIMITED` (`retriable = true`), `InvalidParameter`/`MissingParameter` -> `INVALID_ARGUMENT` (`retriable = false`), 10400/10402 are invalid arguments, 10500/10501 are retryable service errors, other errors (e.g. `10403`, `10406`, `10412`, `InvalidAuthorization`) -> `UPSTREAM_ERROR` (`retriable = false`). Maps `Result.WebResults[].{Title, Url, non-blank Summary else Snippet}`.
- **DeepSeek (`agentscope-extensions-websearch`)**: `POST https://api.deepseek.com/v1/tools/search`, `{"query", "count", "need_content": false}`, clamps `count` to `1..50`, maps `results[].{title, url, non-blank summary else snippet -> snippet}`. HTTP 400/422 (e.g. >128-char query) maps to `INVALID_ARGUMENT` (`retriable = false`) with truncated upstream message.
- **Zhipu (`agentscope-extensions-websearch`)**: Direct REST via JDK `HttpClient` (no `zai-sdk`), `{"search_query", "search_engine": region default or explicit override, "count"}`, clamps `count` to `1..50`, maps `search_result[].{title, link -> url, content -> snippet}`.
  - **Regional routing**: `ZHIPU_SEARCH_API_KEY` resolves to `BIGMODEL_ENDPOINT` (`https://open.bigmodel.cn/api/paas/v4/web_search`); when `ZHIPU_SEARCH_API_KEY` is unset and `ZAI_SEARCH_API_KEY` is set, resolves to `ZAI_ENDPOINT` (`https://api.z.ai/api/paas/v4/web_search`) because domestic BigModel and international Z.AI credentials are isolated.
  - **Error body inspection**: parses `error.code` as text **before** generic HTTP status fallback so `"1113"` (insufficient balance, sometimes returned with HTTP 429) maps to non-retriable `UPSTREAM_ERROR`, `"1302"`/`"1305"` -> `RATE_LIMITED` (`retriable = true`), `"1210"`/`"1213"`/`"1214"` -> `INVALID_ARGUMENT` (`retriable = false`), `"1200"`/`"1234"` -> `UPSTREAM_ERROR` (`retriable = true`), and `"1000"`/`"1001"`/`"1003"`/`"1220"`/`"1301"` -> `UPSTREAM_ERROR` (`retriable = false`).

### 5. Dedicated env-key auto-selection, `HarnessAgent.Builder`, and defensive `WebSearchTool`
- Priority table when `webSearchProvider` is unset:
  1. `100` — `tavily` (`TAVILY_API_KEY`, built into `agentscope-harness`)
  2. `200` — `bocha` (`BOCHA_API_KEY`, via `agentscope-extensions-websearch` SPI)
  3. `300` — `volcengine` (`VOLCENGINE_SEARCH_API_KEY`, via `agentscope-extensions-websearch` SPI)
  4. `400` — `deepseek` (`DEEPSEEK_SEARCH_API_KEY`, via `agentscope-extensions-websearch` SPI)
  5. `500` — `zhipu` (`ZHIPU_SEARCH_API_KEY` -> BigModel; else `ZAI_SEARCH_API_KEY` -> Z.AI, via `agentscope-extensions-websearch` SPI)
- `HarnessAgent.Builder.webSearchProvider(WebSearchProvider)` accepts `null` (resets to auto-selection).
- `HarnessAgent.Builder.webHttpClient(HttpClient)` configures `WebFetchTool` and auto-selected search providers; an explicitly injected `webSearchProvider(...)` uses its own `HttpClient` (documented explicitly on `webHttpClient(...)` Javadoc).
- `HarnessAgentBuilderSupport` captures `b.webSearchProvider` alongside `b.webHttpClient` and forwards it in both `buildGeneralPurposeFactory` and `buildDeclaredFactory`.
- `WebTools.WebSearchTool` defensively handles custom providers returning `null`, lists with `null` elements, or lists exceeding `limit` (`1..10`, default `5`), and converts non-`WebSearchException` exceptions safely through `WebTools.requestError` (with null-safe `hostScope`).
- `@Tool(description = ...)` removes `"Requires TAVILY_API_KEY."`, and `WebTools` / `HarnessAgent.Builder` Javadocs (`disableWebTools()`, `webHttpClient(...)`, `fromAgent(...)`) are updated accordingly.

## Risks / Trade-offs

- **[Dedicated env vars require explicit search setup for DeepSeek/Zhipu/Volcengine]** -> Callers who only have `DEEPSEEK_API_KEY`/`ZHIPU_API_KEY`/`ZAI_API_KEY`/`VOLCENGINE_API_KEY` must either set `*_SEARCH_API_KEY` or pass the key explicitly via `.webSearchProvider(new DeepSeekWebSearchProvider(System.getenv("DEEPSEEK_API_KEY")))`. Document clearly in EN/ZH docs and the `CONFIGURATION_ERROR` message.
- **[Volcengine endpoint clarity]** -> `open.feedcoopapi.com` is Volcengine's SearchInfinity / Doubao standalone search endpoint (distinct from Ark `/api/v3` and IAM AK/SK). Docs must clearly explain which console key to use and how to override `.endpoint(...)` if needed.
- **[Provider query length limits (DeepSeek 128 chars, Zhipu ~70 chars)]** -> Pass `query` transparently without silent truncation and return `INVALID_ARGUMENT` with truncated upstream error message so the model can shorten its query and retry cleanly.
- **[`ServiceLoader` in shaded uber-jar]** -> `agentscope-distribution/agentscope-all/pom.xml` already configures `ServicesResourceTransformer`; verified via `.github/scripts/check-shade-and-bom-sync.sh` and `mvn -B -T1C clean verify`.
- **[Live provider drift vs offline tests]** -> All tests use deterministic offline `HttpServer` and injected `envLookup` (no host env dependency, no real credentials).

## Migration Plan

Additive and backward-compatible:
- Existing `agentscope-harness` callers using `TAVILY_API_KEY`, `new WebTools.WebSearchTool()`, `new WebTools.WebSearchTool(client)`, or `HarnessAgent.builder()` retain constructors and successful output. Tavily HTTP 400 and 422 now report INVALID_ARGUMENT instead of UPSTREAM_ERROR.
- Users of `io.agentscope:agentscope` automatically gain domestic provider discovery; modular users add `io.agentscope:agentscope-extensions-websearch`.
- Rollback is removing `agentscope-extensions-websearch` (and its 3 POM entries) and reverting `agentscope-harness` and doc edits.


## Review corrections

- Default to search-prime for api.z.ai, search_std for BigModel. Preserve explicit engines. Classify 1308/1310 as RATE_LIMITED without immediate retry.
- Use documented Volcengine Custom fields Query, SearchType and Count. Summary is an output field. See https://docs.volcengine.com/docs/networked-search/error-description?lang=zh and https://docs.z.ai/openapi.json.
- Reject invalid Bearer credentials before request construction. Unexpected exceptions must not echo raw messages. A provider exception must only carry model-safe text.
- Empty arrays are valid. Reject missing or malformed result arrays and unknown Bocha error codes. Skip invalid rows before applying the tool limit. If all rows are invalid in a nonempty array, return an upstream error.
- Keep discovery internal, isolate broken declarations, and dispatch default requests without exposing a public client getter. SPI clients are borrowed.
