# Proposal

## Why

Python upstream (`f4d8aeed`) ships a first-class Volcengine Ark / Doubao chat entry (`VolcengineChatModel` + `VolcengineCredential`, `VOLCENGINE_API_KEY`, default `https://ark.cn-beijing.volces.com/api/v3`). Java's generic OpenAI-compatible stack already covers the Ark chat wire behavior (URL join, Bearer auth, model passthrough, `stream_options.include_usage`, `reasoning_content` parse/replay, tool calls/multi-round, usage-only tail absorption), but there is no `volcengine:` SPI provider — users must hand-wire `baseUrl`, env key and `thinking` body params. This change adds the missing first-class entry so Ark reaches parity with the existing DeepSeek/Kimi/GLM/MiniMax provider entries, strictly add-only.

## What Changes

- Add `VolcengineModelProvider` (`providerId "volcengine"`, prefix `volcengine:`) in the existing `agentscope-extensions-model-openai` module, mirroring `DeepSeekModelProvider`: default Ark baseUrl, `VOLCENGINE_API_KEY` env fallback, `enableThinking` → `additionalBodyParam("thinking", {"type": enabled|disabled})` merged user-first, reusing generic `OpenAIChatModel`, conservative `nativeStructuredOutput(false)` / `supportsToolChoiceSpecific(false)`.
- Add `VolcengineFormatter extends OpenAIChatFormatter` overriding `convertMessage` to (a) join ALL `ThinkingBlock`s into `reasoning_content` (Python parity; generic converter replays only the first) and (b) convert audio media blocks into Ark `input_audio` parts — base64 `{data,format}`, remote URL `{url,format}`, `file://` read+encode, MIME→format map for mp3/wav/aac/m4a — rebuilding from source blocks because the generic converter downgrades URL audio to a text placeholder. New files only.
- Add an Ark-specific audio DTO subclass (`OpenAIInputAudio` is non-final; `OpenAIContentPart.setInputAudio` accepts the base type; `OpenAIMessage.content` is a replaceable `Object`), so URL audio needs no shared-class edit.
- Append the provider's fully-qualified class name to the existing `META-INF/services/io.agentscope.core.model.spi.ModelProvider` (additive registration line).
- Add offline provider/formatter tests capturing real HTTP request JSON via `MockWebServer` and feeding mock SSE via a custom `HttpTransport`.
- Add EN/ZH `docs/dev/{en,zh}/integration/model/volcengine.md` pages and additive index/nav links.

Out of scope (explicitly excluded — these are NOT add-only):
- `DataBlock.model_extra` media params — requires changing core public serialized state (`DataBlock` carries only source/id/name).
- Opt-in content-filter exception normalization — cross-provider core contract, not Ark-specific; separate initiative.
- No new Maven module, no BOM/distribution change, no third-party SDK.

## Capabilities

### New Capabilities
- `volcengine-ark-chat`: First-class resolution and request behavior for Volcengine Ark / Doubao chat models through the OpenAI-compatible stack — provider id/prefix, default endpoint and credential convention, thinking-mode mapping, reasoning-content history replay parity, and conservative capability flags.

### Modified Capabilities
<!-- openspec/specs is empty; no existing capability requirements change. -->

## Impact

- Code: `agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai` only — new main classes (`compat/volcengine/VolcengineModelProvider.java`, `compat/volcengine/VolcengineFormatter.java`, an Ark audio DTO subclass extending `OpenAIInputAudio`), one additive SPI services line, new test classes.
- Docs: `docs/dev/en/integration/model/volcengine.md`, `docs/dev/zh/integration/model/volcengine.md`, additive links in both `index.md` and `docs/docs.json` navigation.
- No change to `agentscope-core`, shared OpenAI DTOs/converter/parser, other providers, BOM, distribution, or dependencies.
- Baseline: Java `14f015e2baca4a62b13bf95d07e86542b9d8cea0`; Python reference `f4d8aeedbd0ab907ec0de22ed7ac094af520d860`.
- Assumption recorded: "add-only" permits appending a registration line and additive doc/nav links to existing files; it forbids modifying shared behavior/logic or core public contracts.
