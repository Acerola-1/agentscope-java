# Design

## Context
The ordinary backend holds immutable linked commits, including potentially large historical checkpoint blobs. InvocationRecorder currently collects prior execution and message IDs while JournalProjection reconstructs state. A scalar recoveryPosition cannot carry that information. The public observer also expects every event.

## Goals / Non-Goals
Bound repeated native reads after completed calls, including a new process, while preserving legacy logs and fail-closed recovery. Leave Durable, export, generic observer scans and history tools untouched. Avoid changing the storage SPI, commit naming, event payloads or head format.

## Decisions
- Maintain an optional versioned, checksummed object scoped under the thread prefix. Store the completed head identity, checkpoint location and exact prior identities. Only a writer that has validated the committed state may publish via CAS. Refresh periodically, cap the index size and tolerate failed writes. Do not copy historical state bodies into the index.
- Traverse a short suffix from a pinned head, verifying ancestry, sequences, segment checksums and blobs, including the original checkpoint. Reuse the existing projection fold. Inspection consumes but never creates an index. Public observer overloads retain full scans.
- Restrict eligibility to a completed run with a checkpoint, no unresolved actions or active runs and no intervening facts needed beyond the checkpoint. Fall back on ambiguous histories, extension validation, turn reuse, a missing or divergent point, or pending tools that may depend on pre-boundary results.
- Compare against full replay in tests, including restarts, administrative reads, contexts replaced by compaction, and CAS failure. Measure SQL on SQLite separately from logical read counts. The earlier SessionLog PRs #3988 and #4039 informed the design. Keep independence from the storage and scan refactors in #4085, #4744 and #4953.

## Risks / Trade-offs
The index consumes space proportional to identifiers until the cap. Reading it still costs bytes. Older immutable segments outside a verified suffix are not scrubbed on every invocation. Full scans remain available for auditing. Do not treat a checksum as authentication. Require trusted, immutable committed storage. A stale hint or a long suffix may cost one full replay.
