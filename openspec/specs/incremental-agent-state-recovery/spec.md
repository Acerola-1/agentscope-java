# incremental-agent-state-recovery Specification

## Purpose
Reduce repeated storage reads at ordinary Thread invocation startup and inspection while keeping full replay authoritative.

## Requirements

### Requirement: Reuse a verified committed recovery boundary
A native reader SHALL verify the stored point against the requested head and use the original checkpoint plus committed tail when safe.

#### Scenario: Long conversation across processes
- **WHEN** another instance opens the same stable journal after a clean run
- **THEN** it can reconstruct state without listing old segments or reading the entire history, and inspection writes nothing

#### Scenario: Tail after a checkpoint
- **WHEN** subsequent commits include a crash, dispatch, state change, verification, extension or replacement of context
- **THEN** state, execution position, pending work and deduplication match full replay, falling back if necessary

### Requirement: Optimization cannot authorize skipping necessary events
The implementation SHALL retain exact message and execution identity checks and preserve errors for unresolved actions.

#### Scenario: Invalid or unavailable point
- **WHEN** the hint is absent, outdated, corrupt, from another chain or fails to persist
- **THEN** safe recovery is still possible via the authoritative log and the next eligible writer can refresh the hint

#### Scenario: Recovery is unsafe
- **WHEN** an earlier result might resolve a pending call, a prior Turn is being resumed, or historical extension validation is necessary
- **THEN** the reader must replay the necessary prefix and preserve refusal or continuation semantics

#### Scenario: Other consumers
- **WHEN** the application exports history, supplies an observer or uses a custom or Durable journal
- **THEN** existing scan ranges, ordering and recovery positions remain unchanged

#### Scenario: Application codec suppresses empty collections
- **WHEN** an invocation has no turn ID or the completed prefix contains no accepted messages
- **THEN** empty sets survive refresh and reopen, and recovery matches full replay even if the application omits empty JSON fields

#### Scenario: Incomplete recovery identities
- **WHEN** the envelope checksum is valid but required identity sets, the prior-action flag or the boundary binding are absent or invalid
- **THEN** discard the point before importing identities and recover the complete prefix, preserving any journal validation failures

#### Scenario: Reused terminal identities
- **WHEN** two logs at the same relative path share the final batch ID and end event ID but differ in parent or boundary events
- **THEN** a transplanted index cannot hide unresolved dispatches or alter message deduplication or run reuse checks
