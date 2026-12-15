# Tasks

Implementation targets an isolated git worktree `/tmp/agentscope-java-streaming-tool-delta` on branch `perf/streaming-tool-delta-identity` based on latest `upstream/main` (do not modify the active `feat/durable-saa` working tree).

## 1. Isolated Worktree & Baseline Measurement

- [x] 1.1 Fetch `upstream` and create isolated git worktree `/tmp/agentscope-java-streaming-tool-delta` on branch `perf/streaming-tool-delta-identity` from `upstream/main`; confirm `git status` in `/Users/acerola/Dev/AgentScope/agentscope-java` stays untouched.
- [x] 1.2 Capture baseline before-patch Java 17 micro-benchmark measurements (4 KiB, 16 KiB, 64 KiB, and 256 KiB payloads at 32-byte chunks for both explicit-ID and missing-ID calls, recording wall-clock time and `ThreadMXBean.getThreadAllocatedBytes`) and store the raw benchmark report outside the source repo under `~/agentscope-3/docs/streaming-tool-delta-identity-benchmark.md`.

## 2. Core Implementation (`agentscope-core`)

- [x] 2.1 In `agentscope-core/src/main/java/io/agentscope/core/agent/accumulator/ToolCallsAccumulator.java`, add `@hidden public record ToolCallIdentity(String id, String name) {}`, extract `private ToolCallBuilder findBuilder(String id)` (supporting direct `builders.get(id)`, secondary `candidate.generatedId` matching, and fallback to `lastToolCallKey`), add `@hidden public ToolCallIdentity getToolCallIdentity(String id)`, and refactor `getAccumulatedToolCall(String id)` to use `findBuilder(id)`.
- [x] 2.2 In `agentscope-core/src/main/java/io/agentscope/core/agent/accumulator/ReasoningContext.java`, add `@hidden public ToolCallsAccumulator.ToolCallIdentity getToolCallIdentity(String id)` delegating to `toolCallsAcc.getToolCallIdentity(id)`.
- [x] 2.3 In `agentscope-core/src/main/java/io/agentscope/core/ReActAgent.java`, update `LoopRunner.emitBlockEvents(...)` to resolve both `toolId` and `toolName` via a single `context.getToolCallIdentity(tub.getId())` call (preserving `identity != null ? identity.name() : tub.getName()` null-handling parity for pre-name placeholders), and remove the unused private `resolveToolCallId(...)` helper.

## 3. Unit & Regression Tests (`agentscope-core`)

- [x] 3.1 Add `ToolCallsAccumulatorTest` unit tests for `getToolCallIdentity`: explicit ID, null/empty ID fallback, empty accumulator returning `null`, missing-ID stable `tool_call_<UUID>` generation + lookup by generated ID after adding a second call + `reset()` non-reuse, parallel interleaved calls, placeholder/empty continuation name before real name returning `null`, and confirming incomplete JSON fragments do not trigger JSON parsing or set `parseFailure`.
- [x] 3.2 Add `ReasoningContextTest` unit tests covering `getToolCallIdentity` across fragmented and parallel tool calls, and verify `ToolCallsAccumulatorParseWarningTest` passes unchanged.
- [x] 3.3 Add `ReActAgent` regression tests (in `ReActAgentToolChunkCorrelationTest` / `ReActAgentNewLoopReplyTest` or a dedicated `ReActAgentStreamingToolDeltaTest`) covering: (a) 64 KiB / 2,048-chunk streaming tool call without hooks (verifying start/delta/end ordering, IDs, names, assembled arguments, history, and linear `ThreadMXBean` allocation guarded by `isThreadAllocatedMemorySupported()`), (b) multi-chunk missing-ID tool call correlation, (c) parallel interleaved and mixed-chunk tool calls, (d) truncated/malformed streaming arguments still rejected with `METADATA_MALFORMED_ARGUMENTS` and one sanitized warning, and (e) registered legacy `Hook` still receiving accumulated `ToolUseBlock` in `ReasoningChunkEvent`.
- [x] 3.4 Update `LegacyHookDispatcherChunkTest` to verify `fireReasoningChunk(...)` with a `ToolUseBlock` chunk skips `context.getAccumulatedToolCall(...)` when no hook is registered and still invokes it when a hook is registered.

## 4. After-Patch Benchmark & Verification Gates

- [x] 4.1 Re-run the isolated Java 17 benchmark on the patched worktree and append the before/after comparison table to `~/agentscope-3/docs/streaming-tool-delta-identity-benchmark.md`.
- [x] 4.2 Run targeted tests in the worktree (`mvn -T1C -pl agentscope-core -am -Dtest=ToolCallsAccumulatorTest,ToolCallsAccumulatorParseWarningTest,ReasoningContextTest,ReActAgentToolChunkCorrelationTest,ReActAgentNewLoopReplyTest,LegacyHookDispatcherChunkTest test`, plus any new test class) and confirm every new test executed with 0 failures.
- [x] 4.3 Run full `agentscope-core` format and test check (`mvn -T1C -pl agentscope-core -am spotless:check test`) and `git diff --check`.
- [x] 4.4 Run full repository verification (`mvn -B -T1C clean verify`) if required before PR submission, inspect the complete `git diff` and `git status` for zero unrelated edits, generated output, or secrets, and mark completed tasks `[x]`.

## 5. PR Preparation (Await User Authorization)

- [x] 5.1 Do NOT commit, push, or open a PR without explicit user authorization; present changed files, before/after benchmark table, test results, and the suggested PR title (`perf(core): avoid rebuilding accumulated tool arguments for streaming delta events`) to the user.
