# Tasks

## 1. Constants and Response Phase Extraction

- [x] 1.1 Whitelist `"text.verbosity"` and add `MD_ASSISTANT_MESSAGES` (`"openai.response.messages"`) and `MD_MESSAGE_PHASE` (`"openai.message.phase"`) in `OpenAIOfficialConstants.java`, verified by `ResponsesRequestMapperTest` and `ResponsesResponseParserTest` compilation and execution.
- [x] 1.2 Implement `extractAssistantMessagePhases(...)` in `ResponsesHelper.extractResponseMetadata(...)` so both non-streaming (`ResponsesResponseParser`) and streaming (`ResponsesStreamingAssembler`) paths record `openai.message.phase` and conditional JSON-compatible `openai.response.messages` without polluting metadata when no phase is present; verified by `ResponsesResponseParserTest` (`46` tests) and `ResponsesStreamingAssemblerTest` (`35` tests).

## 2. Request Mapping (`text.verbosity` and Phase Replay)

- [x] 2.1 Refactor `ResponsesRequestMapper.mapOptions(...)` to delegate `responseFormat` and `"text.verbosity"` (`low` / `medium` / `high` with SDK `.validate()`) to a unified `buildTextConfig(...)` helper so verbosity works alone, with `ResponseFormat.text()`, and alongside `json_object` / `json_schema` without overwriting `format`; verified by `ResponsesRequestMapperTest` (`textVerbosity*`, `reasoningEffortAcceptsXhighAndMax`).
- [x] 2.2 Implement `mapAssistantText(...)`, `tryRestoreAssistantMessages(...)`, and `extractAssistantPhase(...)` in `ResponsesRequestMapper.java` to replay single or multi-message assistant `phase` values via `EasyInputMessage.Phase.of(...)` with a concatenated-text consistency guard; verified by `ResponsesRequestMapperTest` (`assistant*Phase*` tests) and `ResponsesMultiAgentFormatterTest` (`encryptedReasoningWithPhasePreservesPhase`).

## 3. Unit, Multi-Agent, and Cross-Turn Tests

- [x] 3.1 Add `TestSdkFixtures.messageItemWithPhase(...)` and cover single/multiple/missing phase extraction and JSON compatibility in `ResponsesResponseParserTest.java` and `ResponsesStreamingAssemblerTest.java`.
- [x] 3.2 Add request-mapping tests for `text.verbosity`, `xhigh` / `max` `reasoningEffort`, unknown-phase forward compatibility, multi-message phase replay, and edited-text fallback in `ResponsesRequestMapperTest.java`.
- [x] 3.3 Add `CrossTurnTest` cases for `text.verbosity` overrides and `gpt-6.2-astra` tool-call round-trips (both non-streaming and streaming via `ReasoningContext`), plus `ResponsesMultiAgentFormatterTest` phase preservation; verified via `mvn -T1C -pl agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai-official -am spotless:apply spotless:check test` (`openai-official` `420` run, `0` failed, `0` errors, `2` pre-existing environment-dependent skips).

## 4. EN & ZH Documentation

- [x] 4.1 Update `docs/dev/en/integration/model/openai-official.md` and `docs/dev/zh/integration/model/openai-official.md` with all seven `reasoningEffort` values (`none` / `minimal` / `low` / `medium` / `high` / `xhigh` / `max`), `text.verbosity`, automatic `openai.message.phase` replay, and GPT-6.2 usage constraints.
- [x] 4.2 Update `docs/dev/en/integration/model/openai.md` and `docs/dev/zh/integration/model/openai.md` to clarify `/v1/chat/completions` vs Responses API requirements for GPT-6.2 tool calling and sampling parameter pass-through; verified via `cd docs && npm test && npm run validate && npm run broken-links` (`20/20` tests, `660` pages validated, `0` broken links).

## 5. Verification & Handover Gates

- [x] 5.1 Run full module Spotless formatting/check and tests (`mvn -T1C -pl agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai-official -am spotless:apply spotless:check test` -> `BUILD SUCCESS`: `agentscope-core` `3512` run / `0` failed / `0` errors / `11` skipped; `openai-official` `420` run / `0` failed / `0` errors / `2` skipped), plus `git diff --check`.
- [x] 5.2 Run docs checks (`cd docs && npm test && npm run validate && npm run broken-links`) after final doc edits and confirm zero broken links or validation failures.
- [x] 5.3 Sync local `main` with `upstream/main` (`5ef06fab9`, including PR `#4399` `ModelContextWindows.OPENAI` `"gpt-6"` prefix `1_050_000`), stage work on branch `feat/openai-official-phase-verbosity`, and re-verify `mvn -T1C -pl agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai-official -am spotless:check test` (`agentscope-core` `3567/0/0/11`, `ModelContextWindowsTest` `13/0/0/0`, `openai-official` `420/0/0/2`), `cd docs && npm test && npm run validate && npm run broken-links`, and `git diff --check`.
- [ ] 5.4 (Optional) Run a live smoke test with `OPENAI_API_KEY` against `gpt-6.2-astra` / `gpt-6.2-sol` verifying multi-turn `phase` replay and `text.verbosity`.
- [x] 5.5 With explicit user authorization, commit the changes on a feature branch (`feat/openai-official-phase-verbosity`, commit `ffb397591`) and open the upstream PR (`https://github.com/agentscope-ai/agentscope-java/pull/4462`).
