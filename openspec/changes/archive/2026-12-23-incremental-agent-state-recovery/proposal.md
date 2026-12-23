# Proposal

## Why
On beta2 and main an ordinary AtomicThreadJournal starts each invocation at sequence zero. Even an uninterrupted, single-process conversation repeatedly reloads old model inputs and state blobs. In a 100-turn synthetic text chat the last invocation read 495 segments and 146 blobs before entering the model. This is separate from thread_history. The older SessionLog anchors proposed in #3988 and #4039 for #3987 do not account for the current InvocationRecorder's message and run identity checks.

## What Changes
- Reuse a verified recovery point after a clean completed run. Keep historical identities for deduplication. Replay only the newer committed suffix when safe.
- Preserve empty identity sets independently of application JSON settings. Reject incomplete hints and verify both the boundary parent and the digest of all events in its batch before reusing identities.
- Preserve full replay on unsupported or ambiguous histories. A discarded or stale optimization must never affect committed state.
- Accelerate native state inspection without updating storage on read. Keep explicit observer scans, transcript export, Durable and custom stores unchanged.
- Compare actual IO on local and SQLite-backed test fixtures, including restart and write overhead.

## Capabilities
### New Capabilities
- `incremental-agent-state-recovery`: bounded recovery of native Thread state after completed runs.

### Modified Capabilities

## Impact
Core journal and invocation startup, Harness integration tests and bilingual dev guides. No event or head schema migration. No changes to search, compaction policy, public recovery cursors or provider integrations.
