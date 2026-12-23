# streaming-tool-delta-identity Specification

## Purpose
Provides an `O(1)` tool-call identity query (`ToolCallIdentity(id, name)`) in `ToolCallsAccumulator` and `ReasoningContext`, and switches `ReActAgent.LoopRunner.emitBlockEvents(...)` to resolve streaming `ToolCallStartEvent` and `ToolCallDeltaEvent` metadata without rebuilding accumulated `ToolUseBlock` snapshots or re-parsing partial JSON on every fragment.

## Requirements

### Requirement: O(1) tool call identity query without argument reconstruction
The system SHALL expose `@hidden` `ToolCallsAccumulator.ToolCallIdentity(String id, String name)` and `@hidden` `getToolCallIdentity(String id)` on `ToolCallsAccumulator` and `ReasoningContext`, returning the call's resolved ID and accumulated non-placeholder name in `O(1)` without copying `rawContent`, cloning `args` or `metadata`, or parsing JSON.

#### Scenario: Explicit provider ID resolves exact identity across parallel interleaved calls
- **WHEN** fragments for parallel tool calls `call_1` (`weather`) and `call_2` (`calculator`) arrive interleaved with placeholder (`__fragment__`) or empty continuation names and incomplete JSON prefixes
- **THEN** `getToolCallIdentity("call_1")` returns `ToolCallIdentity("call_1", "weather")` and `getToolCallIdentity("call_2")` returns `ToolCallIdentity("call_2", "calculator")` without triggering JSON parsing or altering `buildAllToolCalls()` finalization state

#### Scenario: Null or empty ID falls back to the active tool call and returns null when empty
- **WHEN** `getToolCallIdentity(null)` or `getToolCallIdentity("")` is invoked on an empty `ToolCallsAccumulator`
- **THEN** it returns `null`; and when invoked after at least one tool call has been added, it returns the identity of the tool call targeted by `lastToolCallKey`

#### Scenario: Missing provider ID generates and reuses one stable fallback ID across calls and reset
- **WHEN** a tool call is added without a provider ID and `getToolCallIdentity(null)` is invoked before and after adding a second ID-less tool call
- **THEN** the first call lazily generates and returns a single `tool_call_<UUID>` ID that matches `buildAllToolCalls().get(0).getId()`, looking up `getToolCallIdentity(generatedId)` still resolves the first call even after `lastToolCallKey` advances to the second call, the second call receives a distinct ID, and `reset()` clears prior IDs

#### Scenario: Placeholder and empty continuation names never leak before a real name arrives
- **WHEN** an initial fragment arrives with name `"__fragment__"` or `""` before any real tool name has been merged for that builder
- **THEN** `getToolCallIdentity(id).name()` returns `null` rather than exposing `"__fragment__"` or `""`, and returns the real name once a non-placeholder name arrives

### Requirement: ReAct streaming delta dispatch avoids per-chunk snapshot rebuilds
During `ReActAgent` streaming (`streamEvents(...)`) when processing `ToolUseBlock` chunks, `emitBlockEvents(...)` SHALL resolve both `toolId` and `toolName` via a single `context.getToolCallIdentity(tub.getId())` lookup instead of calling `resolveToolCallId(...)` or `context.getAccumulatedToolCall(...)`.

#### Scenario: Large multi-chunk streaming call emits exact deltas with linear allocation
- **WHEN** a model streams a 64 KiB tool argument payload split into 32-byte fragments (2,048+ chunks) with no legacy hooks registered
- **THEN** `streamEvents(...)` emits `ToolCallStartEvent`, one `ToolCallDeltaEvent` per non-empty fragment carrying the real `toolCallId` and `toolCallName`, and `ToolCallEndEvent`, passes the fully assembled arguments to the tool and history, and avoids per-chunk JSON rebuilds (staying within linear memory allocation)

#### Scenario: Missing-ID streaming tool call correlates start, deltas, end, result, and history
- **WHEN** a model streams multiple argument fragments for a tool call whose chunks carry no provider ID (`id` is `null` or `""`)
- **THEN** a single identity lookup per chunk produces one consistent `tool_call_<UUID>` ID and tool name across `ToolCallStartEvent`, all `ToolCallDeltaEvent`s, `ToolCallEndEvent`, `ToolResultEndEvent`, and persisted assistant/tool history

#### Scenario: Mixed-chunk parallel calls preserve per-call identity, execution, and history
- **WHEN** a single `ChatResponse` chunk delivers a trailing `"__fragment__"` for tool call `a` followed immediately by the start block for tool call `b`
- **THEN** `ToolCallDeltaEvent`s for `a`'s trailing fragment retain `a`'s `toolCallId` and `toolCallName`, `b` starts under `b`'s own `toolCallId` and `toolCallName`, and both tools execute with their exact accumulated arguments

### Requirement: Finalization validation and legacy hook snapshot compatibility remain intact
Switching normal streaming event dispatch to `getToolCallIdentity(...)` SHALL NOT alter finalization JSON parsing/validation in `buildAllToolCalls(boolean)` or accumulated snapshot delivery in `LegacyHookDispatcher.fireReasoningChunk(...)`.

#### Scenario: Truncated or malformed streaming tool arguments are rejected with one sanitized warning
- **WHEN** a streamed tool call ends with incomplete or non-object JSON arguments (or hits an output token limit without parsed arguments) after `getToolCallIdentity(...)` ran on every chunk
- **THEN** `buildFinalMessage()` / `buildAllToolCalls(truncated)` marks the block with `ToolUseBlock.METADATA_MALFORMED_ARGUMENTS`, refuses tool execution in the acting phase, and logs at most one sanitized warning without leaking raw argument contents

#### Scenario: Registered legacy hooks still receive accumulated ToolUseBlock snapshots while hookless runs skip snapshot construction
- **WHEN** a legacy `Hook` is registered vs unregistered on `ReActAgent` during `ToolUseBlock` chunk streaming
- **THEN** the registered `Hook` continues receiving the accumulated `ToolUseBlock` snapshot in `ReasoningChunkEvent`, while hookless runs never call `context.getAccumulatedToolCall(...)`
