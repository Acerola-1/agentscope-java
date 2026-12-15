# Proposal

## Why

OpenAI released the GPT-6.2 model family (`gpt-6.2-astra` and `gpt-6.2-sol`) on November 17, 2026. Tool calling on GPT-6.2 models requires the Responses API (`agentscope-extensions-model-openai-official`), where `com.openai:openai-java` was already bumped to `4.109.0` (#4317, including the GPT-6.2 model constants and all seven `ReasoningEffort` tiers: `none`, `minimal`, `low`, `medium`, `high`, `xhigh`, `max`) and `ModelContextWindows.OPENAI` was already updated to `gpt-6 -> 1_050_000` on `upstream/main` (#4399).

Three compatibility gaps remained in `agentscope-extensions-model-openai-official` and user documentation:
1. Under stateless multi-turn execution (`store=false`, the default), `openai-official` dropped `ResponseOutputMessage.phase` (`commentary` / `final_answer`) during response parsing and history replay. OpenAI's Responses API specification explicitly warns that dropping `phase` on assistant messages degrades model performance, and GPT-6.2 drops cached reasoning items when earlier history prefixes change.
2. `text.verbosity` (`low` / `medium` / `high`), recommended to adjust output conciseness on GPT-6.2 Astra's naturally terse default prose, was rejected by `OpenAIOfficialConstants.ADDITIONAL_BODY_PARAMS_WHITELIST` and had no mapping onto `ResponseTextConfig`.
3. English and Chinese integration docs omitted `xhigh` / `max` reasoning effort tiers, `text.verbosity`, automatic assistant `phase` replay, and GPT-6.2 migration constraints (`openai-official` required for tool calling; `temperature` / `top_p` / `none` / `minimal` / `service_tier: flex` rejected by GPT-6.2; prefix edits drop cached reasoning items).

## What Changes

- Preserve assistant `ResponseOutputMessage.phase` in `ResponsesHelper.extractResponseMetadata(...)` under JSON-compatible metadata (`openai.message.phase`, plus `openai.response.messages` when a single response contains multiple text-bearing assistant messages) across both non-streaming (`ResponsesResponseParser`) and streaming (`ResponsesStreamingAssembler` -> `ReasoningContext`) execution paths.
- Replay assistant message phase(s) in `ResponsesRequestMapper.mapAssistantMessage(...)` onto `EasyInputMessage.phase(...)` without client-side enum validation (forward-compatible with future server phase values) and with a text-equality consistency guard so modified message text never replays stale cached message segments.
- Whitelist `"text.verbosity"` in `OpenAIOfficialConstants.ADDITIONAL_BODY_PARAMS_WHITELIST` and unify `ResponseFormat` + `text.verbosity` into a single `ResponseTextConfig` builder in `ResponsesRequestMapper.buildTextConfig(...)` so structured outputs and verbosity coexist without overwriting each other.
- Add unit, streaming, multi-agent formatter, and cross-turn regression tests covering single/multi-message phase preservation and replay, `text.verbosity` validation and coexistence with `response_format`, and `xhigh`/`max` reasoning effort acceptance.
- Update bilingual model integration documentation (`docs/dev/en/integration/model/openai-official.md`, `docs/dev/zh/integration/model/openai-official.md`, `docs/dev/en/integration/model/openai.md`, and `docs/dev/zh/integration/model/openai.md`).
- **Out of Scope**:
  - Modifying `ModelContextWindows.OPENAI` on `main` (already resolved on `upstream/main` in PR #4399; local `main` only needs syncing with `upstream/main`).
  - Model-name-based stripping or client-side rejection of `temperature`, `top_p`, `reasoningEffort=none/minimal`, or `service_tier=flex` (intentionally kept pass-through and documented to avoid brittle model-prefix hardcoding and preserve proxy/gateway compatibility).
  - Changing `EasyInputMessage.Role.SYSTEM` to `DEVELOPER`, upgrading `openai-java` beyond `4.109.0`, or implementing async polling for Responses `background` / `background_options`.

## Capabilities

### New Capabilities
- `openai-responses-gpt62-compat`: Preserves and replays assistant message `phase` (`commentary` / `final_answer`) across stateless Responses API turns, exposes `text.verbosity` configuration alongside structured output formats, verifies GPT-6.2 `reasoningEffort` pass-through, and documents GPT-6.2 compatibility requirements.

### Modified Capabilities
<!-- No existing OpenSpec capability specs exist in openspec/specs/. -->

## Impact

- **Modules modified**:
  - `agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai-official`
  - `docs/dev/en/integration/model/` and `docs/dev/zh/integration/model/` (`openai-official.md`, `openai.md`)
- **APIs & Compatibility**: Non-breaking and backward-compatible. No changes to `agentscope-core`, public builders, or serialized state format when responses do not emit `phase`.
- **Dependencies**: None added; uses existing `com.openai:openai-java:4.109.0` models (`ResponseOutputMessage.Phase`, `EasyInputMessage.Phase`, `ResponseTextConfig.Verbosity`, `ReasoningEffort`).
