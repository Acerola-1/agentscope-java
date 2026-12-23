# Design

## Context

See `proposal.md` for motivation and scope. In `agentscope-extensions-model-openai-official`, requests default to stateless replay (`store=false`) using `com.openai:openai-java:4.109.0`, which already defines `gpt-6.2-astra` / `gpt-6.2-sol` and the seven-level `ReasoningEffort` enum (`none`, `minimal`, `low`, `medium`, `high`, `xhigh`, `max`). Model context windows for `gpt-6*` (`1_050_000`) are already updated on `upstream/main` via PR `#4399`.

During response parsing, both `ResponsesResponseParser.parse(...)` (non-streaming) and `ResponsesStreamingAssembler.StreamingState.handleTerminal(...)` (streaming) call `ResponsesHelper.extractResponseMetadata(Response)` and attach the returned map to `ChatResponse.metadata`, which `ReActAgent` / `ReasoningContext` propagate to `AssistantMessage.metadata`. Conversely, `ResponsesRequestMapper.map(...)` translates `Msg` history and `GenerateOptions` into `ResponseCreateParams`.

## Goals / Non-Goals

**Goals:**
- Preserve and replay `ResponseOutputMessage.phase` (`commentary` / `final_answer`, plus any future server string) identically across non-streaming, streaming (`ReasoningContext`), and `ResponsesMultiAgentFormatter` tool/reasoning passthrough paths.
- Expose `text.verbosity` (`low` / `medium` / `high`) via `additionalBodyParams` while keeping `ResponseFormat` (`json_object` / `json_schema` / `text`) intact.
- Keep zero changes in `agentscope-core` and zero metadata footprint when responses carry no `phase`.

**Non-Goals:**
- Model-name-based filtering/stripping of `temperature`, `top_p`, `reasoningEffort`, or `service_tier`.
- Changing `EasyInputMessage.Role.SYSTEM` to `DEVELOPER`, upgrading `openai-java` beyond `4.109.0`, or adding async polling for `background` / `background_options`.

## Decisions

### Decision 1: Store assistant `phase` on `ChatResponse.metadata` / `Msg.metadata` rather than `TextBlock`
- **Choice**: Store `openai.message.phase` (and `openai.response.messages` when >1 text-bearing assistant message appears in one response) inside `ResponsesHelper.extractResponseMetadata(...)`, which flows automatically into `ChatResponse.metadata` and `ReasoningContext.buildFinalMessage()` -> `Msg.metadata`.
- **Rationale**: `TextBlock` in `agentscope-core` intentionally has no `metadata` map (`TextBlock(String text)`). Adding `metadata` to `TextBlock` would touch `agentscope-core` message serialization, `TextAccumulator`, and equality contracts across all modules. Using `Msg.metadata` keeps the change strictly scoped to `openai-official`, preserves JSON compatibility (`String` and `List<Map<String, Object>>`), and integrates automatically with `ResponsesMultiAgentFormatter` when messages carrying encrypted reasoning or tool calls are passed through.
- **Alternative rejected**: Extending `TextBlock` in `agentscope-core` with a `metadata` field.

### Decision 2: Multi-message `phase` replay with text-equality consistency guard
- **Choice**: When a single response contains multiple text-bearing `ResponseOutputMessage` items and at least one has a `phase`, store both `openai.message.phase` (last non-blank phase) and `openai.response.messages` (ordered list of `{"text", "phase"}` maps). On replay in `ResponsesRequestMapper.tryRestoreAssistantMessages(...)`, emit separate `EasyInputMessage` items only if all entries are valid and their concatenated text exactly equals `collectAssistantText(msg)`. Otherwise fall back to a single `EasyInputMessage` with current `collectAssistantText(msg)` and `openai.message.phase`.
- **Rationale**: Responses API turns that call tools or emit commentary before a final answer can contain multiple `output` message items with distinct phases, while AgentScope collapses text into a single `TextBlock` per `AssistantMessage`. Checking `expectedText.equals(reconstructed.toString())` ensures that if middleware rewrites message text or an assistant `DocumentBlock` reference is rendered into text, stale cached segments are never replayed.
- **Alternative rejected**: Splitting `Msg` into multiple `TextBlock`s or blindly replaying `openai.response.messages` without checking against current `Msg` text.

### Decision 3: Asymmetric validation for `text.verbosity` (fail-fast) vs replayed `phase` (forward-compatible)
- **Choice**: Caller-supplied `text.verbosity` validates eagerly via `ResponseTextConfig.Verbosity.of(verbosity).validate()`, matching existing `reasoning.summary` / `reasoning.context` / `reasoning.mode` / `service_tier` behavior in `ResponsesRequestMapper`. Replayed assistant `phase` values use `EasyInputMessage.Phase.of(phase)` without `.validate()`, and extraction catches `RuntimeException` if a future non-string JSON phase appears.
- **Rationale**: User configuration mistakes on `text.verbosity` should fail fast locally, whereas history replay echoes server-generated values that may expand in future OpenAI API revisions without an immediate SDK bump.
- **Alternative rejected**: Calling `.validate()` on `EasyInputMessage.Phase.of(...)` during history replay.

### Decision 4: Unified `ResponseTextConfig` builder in `ResponsesRequestMapper.buildTextConfig(...)`
- **Choice**: Replace direct `builder.text(...)` inside `ResponseFormat` handling with `buildTextConfig(options, strictJsonSchema)` that merges `format` and `text.verbosity` into one `ResponseTextConfig`.
- **Rationale**: In `ResponseCreateParams.Builder`, calling `builder.text(...)` twice overwrites the first `ResponseTextConfig`. Merging both fields guarantees `text.verbosity` works alone, with `ResponseFormat.text()`, and alongside `json_object` / `json_schema` (preserving `strict` settings), while still omitting `params.text()` when only `ResponseFormat.text()` is passed without `verbosity`.
- **Alternative rejected**: Calling `builder.text(...)` in separate steps.

### Decision 5: Pass-through contract for GPT-6.2 unsupported sampling/tier fields
- **Choice**: Keep `temperature`, `topP`, `reasoningEffort`, and `service_tier` pass-through without model-prefix interception, and document GPT-6.2 restrictions clearly in EN/ZH integration docs.
- **Rationale**: Avoids hardcoding brittle model-name prefix rules across official endpoints, Azure/enterprise deployments, and OpenAI-compatible proxies; matches user decision during design alignment.
- **Alternative rejected**: Stripping `temperature` / `topP` on `gpt-6.2*` (as done in `KimiFormatter`) or client-side throwing on `gpt-6.2*`.

## Change Matrix

| Artifact | Action | Summary |
| --- | --- | --- |
| `agentscope-extensions-model-openai-official/.../OpenAIOfficialConstants.java` | Modified | Whitelist `"text.verbosity"`; add `MD_ASSISTANT_MESSAGES` and `MD_MESSAGE_PHASE` |
| `agentscope-extensions-model-openai-official/.../ResponsesHelper.java` | Modified | Add `extractAssistantMessagePhases(...)` in `extractResponseMetadata(...)` |
| `agentscope-extensions-model-openai-official/.../ResponsesRequestMapper.java` | Modified | Add `buildTextConfig(...)` and `mapAssistantText(...)` / `tryRestoreAssistantMessages(...)` |
| `agentscope-extensions-model-openai-official/.../TestSdkFixtures.java` | Modified | Add `messageItemWithPhase(String, ResponseOutputMessage.Phase)` helper |
| `agentscope-extensions-model-openai-official/.../ResponsesResponseParserTest.java` | Modified | Verify single/multi-message `phase` metadata extraction and omission when absent |
| `agentscope-extensions-model-openai-official/.../ResponsesStreamingAssemblerTest.java` | Modified | Verify streaming terminal metadata preserves single/multi-message `phase` |
| `agentscope-extensions-model-openai-official/.../ResponsesRequestMapperTest.java` | Modified | Verify `text.verbosity` (valid/invalid/coexistence), `xhigh`/`max` effort, and phase replay/fallback |
| `agentscope-extensions-model-openai-official/.../CrossTurnTest.java` | Modified | Verify cross-turn `text.verbosity` override and `gpt-6.2-astra` non-streaming & streaming `ReasoningContext` round-trips |
| `agentscope-extensions-model-openai-official/.../ResponsesMultiAgentFormatterTest.java` | Modified | Verify encrypted-reasoning passthrough preserves assistant `phase` |
| `docs/dev/{en,zh}/integration/model/openai-official.md` | Modified | Document 7 `reasoningEffort` levels, `text.verbosity`, `openai.message.phase`, and GPT-6.2 notes |
| `docs/dev/{en,zh}/integration/model/openai.md` | Modified | Clarify `/v1/chat/completions` vs Responses API requirement for GPT-6.2 tool calling and sampling pass-through |

## Risks / Trade-offs

- **Multiple `reasoning` items in one response** → Existing parser/assembler retains only the first non-empty `encrypted_content`; unchanged here and deferred if interleaved server-tool multi-reasoning replay becomes necessary later.
- **No live API execution in offline CI** → Covered by SDK builder contract tests and streaming/non-streaming cross-turn tests; optional live smoke test against `gpt-6.2-astra` / `gpt-6.2-sol` is tracked in `tasks.md` for handover.
- **Local branch context-window table lag** → Local `main` is behind `upstream/main` PR `#4399` (`ModelContextWindows.OPENAI` `"gpt-6"` prefix); syncing with `upstream/main` before opening an upstream PR resolves this without duplicating `#4399` changes.
