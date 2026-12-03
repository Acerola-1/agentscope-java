# Design

## Context

See proposal.md - Why. The generic OpenAI-compatible stack (`OpenAIChatModel`, `OpenAIChatFormatter`, `OpenAIResponseParser`, `OpenAIClient`) already implements the Ark chat wire behavior; `DeepSeekModelProvider` is the proven add-only pattern for a first-class compatible provider entry. Constraint: this change is strictly add-only — no edits to shared DTOs/converter/parser, no `agentscope-core` changes, no new module/dependency. Baseline Java `14f015e2`, Python reference `f4d8aeed`.

## Goals / Non-Goals

**Goals:**
- Reach `volcengine:` parity with existing compatible provider entries using only new files plus additive registration/nav lines.
- Isolate the formatter deltas (multi-thinking-block reasoning join + Ark audio input conversion) inside a new Ark-specific subclass and DTO subclass so other providers and shared classes are untouched.

**Non-Goals:**
- No modification of `OpenAIMessageConverter`, `OpenAIConverterUtils`, `OpenAIInputAudio`, or any shared class.
- No core `DataBlock`/serialized-state change; no cross-provider content-filter contract.
- No hardcoded model context-window table (caller may set `contextWindowSize`); no live Ark verification in this change.

## Decisions

- **Reuse the generic OpenAI chat model.** The provider configures Ark defaults, thinking options and the formatter. The existing `OpenAIChatModel` handles HTTP, response parsing, tool calls and retries.
- **Prepare Ark requests on subscription.** The provider wraps the configured model in `VolcengineModel`. The wrapper defers `delegate.stream(...)` and subscribes on `ModelSchedulers.requests()` so the formatter reads and base64-encodes local audio off the caller's Reactor event-loop thread. `OpenAIChatModel` formats messages before it schedules HTTP work, so the wrapper schedules request preparation and the delegate schedules the HTTP stage. The wrapper forwards the delegate's model name, capabilities and provider-attempt reporting.
- **Multi-thinking join via a new `VolcengineFormatter extends OpenAIChatFormatter`.** Override `convertMessage` to delegate to `super` for all non-thinking behavior, then replace `reasoning_content` with the newline-join of ALL thinking blocks on assistant turns. Alternative (edit generic `OpenAIMessageConverter` to join all blocks) rejected: shared blast radius across every compatible provider, not add-only. The override is a new file; generic single-block behavior for other providers is unchanged.
- **Thinking merge precedence mirrors DeepSeek.** Provider derives `thinking` defaults from `enableThinking` and merges them UNDER caller `GenerateOptions` via `GenerateOptions.mergeOptions(userOptions, providerDefaults)`, so a caller `additionalBodyParam("thinking", …)` wins. Unset `enableThinking` contributes no default, leaving the field absent.
- **Conservative capability flags.** Default `nativeStructuredOutput(false)` and `supportsToolChoiceSpecific(false)` because no live Ark regression exists (#393's Doubao E2E was `@Disabled`, #428 deleted it). Alternative (assume true like the generic OpenAI provider) rejected: would send unverified `response_format`/named `tool_choice` to Ark. Callers opt in via context options; revisit after a user-run smoke test.
- **Additive registration and docs.** Append one line to the existing SPI services file; add new doc pages and additive index/nav links. These are additive edits, not shared-behavior modifications, consistent with the recorded add-only assumption.
- **Audio input via an Ark-specific DTO subclass + formatter-owned conversion (add-only).** `OpenAIInputAudio` is non-final, `OpenAIContentPart.setInputAudio` accepts the base type, and `OpenAIMessage.content` is a replaceable `Object`, so a new `ArkInputAudio` subclass adds `url` without editing shared classes. `VolcengineFormatter` rebuilds audio parts from source blocks (the generic converter downgrades URL audio to a text placeholder), owns the MIME→format map (mp3/wav/aac/m4a) and the `file://` read+encode path with platform path handling. Jackson must serialize the subclass `url` through the base-typed setter — asserted in tests. Alternative (edit shared `OpenAIInputAudio`/`OpenAIConverterUtils`) rejected: shared blast radius, not add-only.
- **Thinking merge uses Java whole-object replacement, diverging from Python.** `GenerateOptions.mergeOptions` merges `additionalBodyParams` by top-level key, so a caller `thinking` object replaces the derived default entirely. Python instead inner-merges (`_volcengine/_model.py:252-264`): `enableThinking=true` + caller `thinking={"budget_tokens":1024}` keeps `type:"enabled"`. Java's whole-object convention is shared with DeepSeek et al.; matching Python inner-merge would need provider-specific merge logic that diverges from the mirrored pattern. Accepted divergence for this change, recorded in the spec scenario; a caller wanting both fields supplies the full `thinking` object including `type`.

## Risks / Trade-offs

- [Formatter override could regress single-block/tool/media replay] → Delegate to `super.convertMessage` and only adjust `reasoning_content`; cover single-block, no-thinking, tool-call and media turns in formatter tests asserting parity with generic output.
- [Conservative flags under-use real Ark native capabilities] → Caller can override via context; document the opt-in; defer enabling defaults until a live smoke confirms support.
- [No default-running Ark regression on main] → Acceptance is offline only (captured HTTP JSON + mock SSE); "request constructs correctly" is explicitly NOT "online model supports the parameter". Live smoke deferred to user with their own key/deployment.
- [Audio subclass serialization / `file://` platform paths] → Assert captured JSON emits `url` for remote-URL audio and `data` for base64/`file://`; use portable temp-dir fixtures and mirror Python's drive/UNC path handling; unsupported audio MIME must not be silently mislabeled `mp3`. `model_extra` and content-filter remain out of scope (not add-only); Ark media-param/error parity is partial until those land.
- [Partial caller `thinking` object drops the derived `type`] → Documented as Java whole-object-replacement convention (spec scenario); caller supplies the full object including `type` when both are needed. Revisit only if exact Python inner-merge parity is later required.

## Migration Plan

Additive only; no data or API migration. Rollback = remove the appended SPI line and delete the new provider/formatter/test/doc files. No existing behavior changes for other providers.

## Open Questions

- Whether to also accept an `ARK_API_KEY` env alias alongside `VOLCENGINE_API_KEY` (Python examples use `VOLCENGINE_API_KEY`). Deferrable: does not change the spec's credential contract or task breakdown; can be added later if users request it.
