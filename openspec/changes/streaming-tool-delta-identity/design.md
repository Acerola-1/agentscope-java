# Design

## Context

In `agentscope-core`, streamed model responses flow through `ReActAgent.LoopRunner.preparedModelCallStream(...)`:

1. `context.processChunk(chunk)` appends each `ToolUseBlock` fragment into `ToolCallsAccumulator` (merging `toolId`, non-placeholder `name`, `input`, `rawContent` via `StringBuilder.append(...)`, and `metadata`) and emits normalized per-block chunk messages (enriching missing IDs from `getCurrentToolCallId()`).
2. If legacy hooks are registered (`hookDispatcher.hasHooks()`), `LegacyHookDispatcher.fireReasoningChunk(...)` builds a full accumulated `ToolUseBlock` snapshot; when no legacy hooks are registered, PR `#3961` skips that dispatch entirely.
3. `emitBlockEvents(...)` translates each normalized block into `AgentEvent`s (`ToolCallStartEvent` and `ToolCallDeltaEvent`).

When PR `#4502` fixed mixed-chunk tool name correlation, `emitBlockEvents(...)` began calling `context.getAccumulatedToolCall(toolId)` to fetch the accumulated `name`. Because `getAccumulatedToolCall(String)` calls `ToolCallBuilder.build()`, every streaming tool fragment copies `args`, copies the entire `rawContent` prefix into a `String`, attempts full `Map.class` JSON deserialization (throwing and catching on incomplete prefixes), runs `JsonUtils.isValidJsonObject(...)` a second time, copies `metadata` for the malformed marker, and constructs a `ToolUseBlock` solely to read `.getName()`. When the model omits a provider tool call ID, `resolveToolCallId(tub, context)` invokes `context.getAccumulatedToolCall(null)` first, causing `build()` to run twice per fragment.

Meanwhile, `StreamChatResponseAggregator` in `agentscope-extensions-studio` only invokes `toolCallsAcc.buildAllToolCalls()` once inside `getResponse()`, so it is unaffected.

## Goals / Non-Goals

**Goals:**
- Reduce per-fragment tool identity resolution in `ReActAgent.emitBlockEvents(...)` from `O(n)` copying + double JSON parsing per chunk (`O(n²)` total) to `O(1)` field reads.
- Eliminate the double lookup/build on streams that omit provider tool call IDs while preserving stable `tool_call_<UUID>` correlation across start, delta, end, result, and final message history.
- Keep `ToolCallStartEvent`, `ToolCallDeltaEvent`, `ToolCallEndEvent`, mixed-chunk correlation, final JSON validation/malformed-argument rejection, warn-once behavior, and legacy `Hook` snapshots identical.
- Keep changes surgical and isolated from open PRs `#4682` (`ModelCallBlockLifecycle`) and `#4197` (`concatMapIterable`).

**Non-Goals:**
- Implementing an incremental/streaming JSON parser (events emit raw JSON delta text rather than partial parsed maps).
- Modifying `LegacyHookDispatcher.fireReasoningChunk(...)` snapshot behavior when legacy hooks are present.
- Changing `ToolCallsAccumulator.getCurrentToolCallId()` or `ReasoningContext.enrichToolUseBlockWithId(...)` behavior for late provider IDs.
- Altering `StreamChatResponseAggregator` or adding user-facing configuration/docs.

## Decisions

### Decision 1: Single `ToolCallIdentity(String id, String name)` record vs separate `getId` / `getName` methods
- **Choice**: Add a `@hidden` Java 17 record `public record ToolCallIdentity(String id, String name) {}` on `ToolCallsAccumulator` and expose `@hidden public ToolCallIdentity getToolCallIdentity(String id)` on both `ToolCallsAccumulator` and `ReasoningContext`.
- **Rationale**: `emitBlockEvents(...)` requires both `toolId` and `toolName` for the same `ToolUseBlock` chunk. Returning both in one record guarantees they come from the exact same `ToolCallBuilder`, avoids two separate lookup calls, eliminates `resolveToolCallId(tub, context)`, and ensures missing-ID streams only invoke `builder.resolveId()` once per chunk without ever touching `rawContent` or `JsonUtils`.
- **Alternative rejected**: Adding separate `getToolCallId(id)` and `getToolCallName(id)` methods, which doubles the lookup plumbing and can diverge on missing-ID fallback keys.

### Decision 2: Shared `findBuilder(String id)` lookup with secondary `generatedId` matching
- **Choice**: Extract a private `findBuilder(String id)` helper in `ToolCallsAccumulator` shared by `getAccumulatedToolCall(String)` and `getToolCallIdentity(String)`:
  1. If `id != null && !id.isEmpty()`:
     - First check `builders.get(id)` (`O(1)`).
     - If absent, scan `builders.values()` for a builder whose `generatedId` equals `id` (`O(parallel calls)`, typically very small).
  2. Otherwise (or if still not found), return `lastToolCallKey != null ? builders.get(lastToolCallKey) : null`.
- **Rationale**: Preserves `O(1)` direct provider-ID lookup and existing fallback to `lastToolCallKey`, while fixing an edge case for ID-less calls: once a missing-ID builder lazily generates `tool_call_<UUID>` and a subsequent parallel call shifts `lastToolCallKey`, looking up the first call by its generated `toolCallId` still resolves the exact first builder instead of falling back to the second tool call.
- **Alternative rejected**: Indexing `generatedId` in a second `HashMap` or skipping secondary matching; scanning `builders.values()` avoids extra map allocations for normal provider-ID calls while handling parallel ID-less lookups accurately.

### Decision 3: Exact `toolName` null/placeholder parity in `ReActAgent.emitBlockEvents(...)`
- **Choice**: Replace lines in `ReActAgent.LoopRunner.emitBlockEvents(...)` with:
  ```java
  } else if (withToolEvents && block instanceof ToolUseBlock tub) {
      ToolCallsAccumulator.ToolCallIdentity identity =
              context.getToolCallIdentity(tub.getId());
      String toolId =
              (tub.getId() != null && !tub.getId().isEmpty())
                      ? tub.getId()
                      : (identity != null ? identity.id() : null);
      String toolName = identity != null ? identity.name() : tub.getName();
      blockLifecycle.startToolCall(toolId, toolName, events);
      if (tub.getContent() != null && !tub.getContent().isEmpty()) {
          events.add(
                  new ToolCallDeltaEvent(
                          blockLifecycle.replyId,
                          toolId != null ? toolId : "",
                          toolName,
                          tub.getContent()));
      }
  }
  ```
  and remove the now-unused private `resolveToolCallId(ToolUseBlock, ReasoningContext)` method.
- **Rationale (Critical Pitfall)**: `toolName` MUST evaluate `identity != null ? identity.name() : tub.getName()`, **not** `identity != null && identity.name() != null ? identity.name() : tub.getName()`. When a chunk arrives with a placeholder (`__fragment__`) or empty name before any real tool name is observed, `builder.name` is `null`; the previous code (`accumulated != null ? accumulated.getName() : tub.getName()`) propagated `null` rather than leaking `"__fragment__"` into `ToolCallDeltaEvent`. Keeping the exact expression preserves 100% behavioral parity.

### Decision 4: Preserve `getAccumulatedToolCall`, `getCurrentToolCallId`, `LegacyHookDispatcher`, and finalization
- **Choice**: Keep `getAccumulatedToolCall(String id)` delegating to `findBuilder(id)` → `builder.build()`, keep `LegacyHookDispatcher.fireReasoningChunk(...)` unchanged (guarded by `hookDispatcher.hasHooks()`), keep `getCurrentToolCallId()` / `enrichToolUseBlockWithId(...)` unchanged, and keep `buildFinalMessage()` → `buildAllToolCalls(outputLimitReached)` as the sole finalization boundary.
- **Rationale**: Registered legacy hooks explicitly contract to receive the full accumulated `ToolUseBlock` snapshot in `ReasoningChunkEvent`. Final JSON parsing, `isValidJsonObject` validation, `truncated && finalArgs.isEmpty()` detection, `METADATA_MALFORMED_ARGUMENTS` tagging, and `warnIfMalformedOnce` remain untouched so malformed-argument safety and warning behavior cannot regress. Also note: because `getToolCallIdentity` does not call `build()`, it never sets `parseFailure` mid-stream—and `buildAllToolCalls(truncated)` still sets and clears/warns accurately at stream end.

## Change Matrix

Target worktree: `/tmp/agentscope-java-streaming-tool-delta` (branch `perf/streaming-tool-delta-identity`, based on `upstream/main`).

| Artifact | Action | Change Summary |
| --- | --- | --- |
| `agentscope-core/.../accumulator/ToolCallsAccumulator.java` | Modified | Add `@hidden record ToolCallIdentity(String id, String name)`, extract `findBuilder(String id)` (direct + `generatedId` + `lastToolCallKey`), add `@hidden getToolCallIdentity(String id)`, refactor `getAccumulatedToolCall(String)` |
| `agentscope-core/.../accumulator/ReasoningContext.java` | Modified | Add `@hidden getToolCallIdentity(String id)` delegating to `toolCallsAcc.getToolCallIdentity(id)` |
| `agentscope-core/.../ReActAgent.java` | Modified | Resolve `toolId` and `toolName` in `emitBlockEvents(...)` via `context.getToolCallIdentity(tub.getId())`; remove unused `resolveToolCallId(...)` |
| `agentscope-core/.../test/.../ToolCallsAccumulatorTest.java` | Modified | Unit tests for `getToolCallIdentity`: explicit ID, null/empty fallback, missing-ID UUID reuse + post-second-call lookup + `reset()`, parallel calls, placeholder pre-name `null`, zero JSON parsing side effects |
| `agentscope-core/.../test/.../ReasoningContextTest.java` | Modified | Unit tests for `ReasoningContext.getToolCallIdentity` across fragments and parallel calls |
| `agentscope-core/.../test/.../ReActAgentToolChunkCorrelationTest.java` / `ReActAgentNewLoopReplyTest.java` (or new `ReActAgentStreamingToolDeltaTest.java`) | Modified / Added | Regression tests for 64 KiB / 2,048-chunk stream (event sequence, IDs, names, delta concat, args, history, guarded `ThreadMXBean` allocation bound), missing-ID chunks, mixed/parallel chunks, truncated malformed calls, and registered legacy hook snapshot |
| `agentscope-core/.../test/.../LegacyHookDispatcherChunkTest.java` | Modified | Verify `ToolUseBlock` chunk skips `getAccumulatedToolCall` when no hook is registered and receives accumulated `ToolUseBlock` when a hook is registered |
| `~/agentscope-3/docs/streaming-tool-delta-identity-benchmark.md` | Added (outside repo) | Reproducible before/after latency and `ThreadMXBean` allocation benchmark table (4 KiB / 16 KiB / 64 KiB / 256 KiB, explicit ID & missing ID) |

## Verification & Benchmark Plan

- **Parallel-safe tests**: Do not mutate global `JsonUtils.setJsonCodec(...)` in unit tests so `-T1C` Surefire runs remain race-free; verify zero `JsonUtils` parsing via incomplete-JSON behavior, `buildAllToolCalls()` parse-state checks, Mockito `verify(context, never()).getAccumulatedToolCall(...)` in hookless `LegacyHookDispatcherChunkTest`, and guarded `ThreadMXBean` allocation assertions (guarded by `ThreadMXBean.isThreadAllocatedMemorySupported()` and `isThreadAllocatedMemoryEnabled()`).
- **Benchmark harness**: Run an isolated Java 17 driver (against unpatched `upstream/main` and patched `perf/streaming-tool-delta-identity`) measuring wall time and `com.sun.management.ThreadMXBean.getThreadAllocatedBytes` at 4 KiB, 16 KiB, 64 KiB, and 256 KiB (32-byte fragments) for both explicit-ID and missing-ID streams, saving outputs outside the repo under `~/agentscope-3/docs/streaming-tool-delta-identity-benchmark.md`.
- **Maven checks**: Run targeted regression suites, `mvn -T1C -pl agentscope-core -am spotless:check test`, `git diff --check`, and `mvn -B -T1C clean verify` (if required for cross-module confidence) prior to user PR authorization.

## Risks / Trade-offs

- **Merge adjacency with open PRs `#4682` and `#4197`** → Both PRs touch `ReActAgent.LoopRunner.emitBlockEvents(...)` or its caller. Keeping our `ReActAgent.java` edit limited to the `ToolUseBlock` branch of `emitBlockEvents(...)` and removing `resolveToolCallId` minimizes conflict surface to 3–5 adjacent lines.
- **Registered legacy hooks still incur snapshot cost** → Intentional to preserve `ReasoningChunkEvent.getAccumulated()` compatibility; `LegacyHookDispatcher` is already `@Deprecated(forRemoval = true, since = "2.0.0")`, and hookless runs skip it completely.
- **`generatedId` secondary scan in `findBuilder`** → Linear over active tool calls in one assistant turn when a generated fallback ID is queried; negligible for normal parallel tool call counts (1–10) while direct provider-ID lookups remain `O(1)`.
