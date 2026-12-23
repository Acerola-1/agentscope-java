# Proposal

## Why

During streaming model responses on `upstream/main` (`2.1.0-SNAPSHOT`), `ReActAgent.LoopRunner.emitBlockEvents(...)` resolves the active tool call's name on every streamed `ToolUseBlock` fragment by calling `context.getAccumulatedToolCall(toolId)` (added in PR `#4502` to preserve tool names across mixed streaming chunks).

However, `ToolCallsAccumulator.getAccumulatedToolCall(String)` delegates directly to `ToolCallBuilder.build()`, which is designed for finalization rather than per-fragment identity lookup. On every arriving fragment, `build()` executes all of the following work purely to let `emitBlockEvents(...)` read `.getName()` and discard the built object:

1. Copies the accumulated `args` map (`new HashMap<>(args)`).
2. Copies the entire accumulated raw JSON prefix via `rawContent.toString()`.
3. Runs `JsonUtils.getJsonCodec().fromJson(rawContentStr, Map.class)`, scanning the whole prefix to EOF and throwing/catching a parse exception while JSON is incomplete.
4. Runs `JsonUtils.isValidJsonObject(rawContentStr)`, opening a second Jackson `JsonParser` and scanning the whole prefix a second time.
5. Copies `metadata` to attach `ToolUseBlock.METADATA_MALFORMED_ARGUMENTS` and constructs a full `ToolUseBlock`.

Even worse, when a model omits the provider tool call ID on streamed fragments, `ReActAgent.LoopRunner.resolveToolCallId(...)` first calls `context.getAccumulatedToolCall(null)` to obtain the generated fallback ID, and the immediately following line in `emitBlockEvents(...)` calls `context.getAccumulatedToolCall(toolId)` again—triggering **two** full rebuilds and JSON parse passes per fragment.

Because each fragment triggers work proportional to the accumulated JSON size so far, streaming large tool arguments (such as multi-kilobyte `write_file` source payloads) produces `O(n²)` allocation and CPU overhead: roughly ~74 MiB allocated and ~93 ms spent for a single 64 KiB ASCII payload split into 32-byte chunks, scaling quadratically to multi-gigabyte short-lived garbage at 1 MiB+ (and 2x higher when UTF-16/Chinese characters appear in `StringBuilder` / `String`). Meanwhile, `ToolCallDeltaEvent` only needs `toolCallId` and `toolCallName` alongside the raw incremental chunk content (`tub.getContent()`), both of which are already maintained directly as fields on `ToolCallBuilder`.

## What Changes

- Add an immutable lightweight record `ToolCallsAccumulator.ToolCallIdentity(String id, String name)` (`@hidden`) and `ToolCallsAccumulator.getToolCallIdentity(String id)` (`@hidden`) that return `builder.resolveId()` and `builder.name` in `O(1)` without touching `rawContent`, `args`, `metadata`, or JSON parsing.
- Extract a private `findBuilder(String id)` helper in `ToolCallsAccumulator` shared by `getAccumulatedToolCall(String)` and `getToolCallIdentity(String)`, supporting direct key lookup (`builders.get(id)`), secondary matching on lazily generated fallback IDs (`candidate.generatedId`), and fallback to `lastToolCallKey`.
- Expose a `@hidden` passthrough `ReasoningContext.getToolCallIdentity(String id)` delegating to `toolCallsAcc.getToolCallIdentity(id)`.
- Update `ReActAgent.LoopRunner.emitBlockEvents(...)` to resolve both `toolId` and `toolName` through a single `context.getToolCallIdentity(tub.getId())` call (preserving `identity != null ? identity.name() : tub.getName()` null-handling parity for pre-name placeholders), and remove the now-unused private `resolveToolCallId(...)` helper.
- Keep `getAccumulatedToolCall(String)` and `LegacyHookDispatcher.fireReasoningChunk(...)` intact for registered legacy `Hook` consumers, and keep `buildFinalMessage()` / `buildAllToolCalls(boolean)` final JSON parsing, truncation detection, `METADATA_MALFORMED_ARGUMENTS` marking, and warn-once logging unchanged.
- Add unit and end-to-end regression tests covering explicit IDs, missing provider IDs (stable `tool_call_<UUID>` reuse without double rebuild), parallel interleaved tool calls, mixed chunks, placeholder/empty continuation names, truncated/malformed arguments, legacy hook compatibility, and large multi-chunk streaming.
- Record reproducible before/after latency and allocation measurements outside the source repository under `~/agentscope-3/docs/` (per `AGENTS.md`).
- **Out of Scope**:
  - Writing an incremental/streaming JSON parser (`ToolCallDeltaEvent` carries raw JSON string fragments, not parsed argument maps).
  - Changing `LegacyHookDispatcher.fireReasoningChunk(...)` accumulated snapshot semantics when legacy hooks are registered.
  - Modifying `ToolCallsAccumulator.getCurrentToolCallId()` or `ReasoningContext.enrichToolUseBlockWithId(...)` semantics (late provider ID behavior stays unchanged per PR `#4167`).
  - Changing `ModelCallBlockLifecycle` (avoid overlap with open PR `#4682`) or Reactor chunk operators (avoid overlap with open PR `#4197`).
  - Updating user-facing documentation under `docs/` (pure internal hot-path optimization; no public API, configuration, or event payload change).

## Capabilities

### New Capabilities
- `streaming-tool-delta-identity`: `O(1)` tool-call identity resolution (`id` and `name`) for streaming `ToolCallStartEvent` and `ToolCallDeltaEvent` dispatch without per-chunk JSON copying or parsing, while preserving finalization validation and legacy hook snapshots.

### Modified Capabilities
<!-- No existing OpenSpec capability specs exist in openspec/specs/ for tool accumulation. -->

## Impact

- **Target branch / version**: `upstream/main` (`2.1.0-SNAPSHOT`), staged in isolated git worktree `/tmp/agentscope-java-streaming-tool-delta` on branch `perf/streaming-tool-delta-identity` (suggested PR title: `perf(core): avoid rebuilding accumulated tool arguments for streaming delta events`).
- **Modules modified**: `agentscope-core` only (`ToolCallsAccumulator`, `ReasoningContext`, `ReActAgent`, plus unit and integration tests).
- **APIs & Compatibility**: Backward-compatible; no public `Agent`, builder, serialized state, or `AgentEvent` payload changes (`ToolCallsAccumulator` and `ReasoningContext` are marked `@hidden`).
- **Dependencies**: None added.
