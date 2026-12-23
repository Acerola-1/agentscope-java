# incremental-thread-history-projection Specification

## Purpose
Provides an incremental, `asOfSeq`-consistent thread history projection (`ThreadHistory.Projection`) with `O(1)` message/anchor lookups and `O(k)` tail slicing, eliminates redundant full-journal bulk loads and double commit parsing on incremental tail scans in `AtomicThreadJournal`, and integrates a bounded LRU projection cache into `ThreadHistoryTool` for `thread_history` and `thread_search`.

## Requirements

### Requirement: Incremental thread history projection preserves full transcript semantics
`ThreadHistory.Projection` SHALL maintain the ordered transcript view up to `(asOfSeq, commitId)` using the exact folding rules of `ThreadHistory.transcript(ThreadJournal)` (`state/initialized`, `message/user`, `message/assistant`, `tool/result` with `putIfAbsent` precedence, and `run/output` overwriting an existing message ID in place while preserving its original chronological insertion slot), scanning only `(asOfSeq, head.seq()]` when advancing over appended commits.

#### Scenario: Equivalent folding across state/initialized, run/output in-place update, duplicate IDs, and non-message events
- **WHEN** a journal contains `state/initialized` with baseline messages, `message/user`, `message/assistant`, `tool/result`, `state/checkpoint`, `model/chunk`, `request/prepared`, duplicate non-`run/output` IDs, and a `run/output` event updating an earlier assistant message ID
- **THEN** advancing a `ThreadHistory.Projection` across any sequence of commits produces the exact same `(asOfSeq, messages)` list as `ThreadHistory.transcript(log)`, retaining the earlier insertion slot for the `run/output`-updated message and ignoring duplicate non-`run/output` IDs and non-message events

#### Scenario: Incremental delta catch-up scans only newly committed events
- **WHEN** a `ThreadHistory.Projection` already at `(asOfSeq = K, commitId = C1)` is advanced after new events are committed up to `(seq = K + D, commitId = C2)`
- **THEN** `advance(log)` reads `scanMetadata(K, K + D)` rather than `scanMetadata(0, K + D)` and incorporates only the delta events before returning `asOfSeq = K + D`

#### Scenario: Unchanged head sequence and commitId trigger zero scans even across lease epoch changes
- **WHEN** `log.head()` returns the same `seq` and non-null `commitId` already held by the projection—even if `epoch`, `owner`, or `leaseUntil` changed via writer lease acquire, renew, or release
- **THEN** the projection performs zero `scan` or `scanMetadata` calls and serves the cached state at `asOfSeq`

#### Scenario: Reset, commitId divergence, or null commitId triggers safe full rebuild
- **WHEN** `log.head()` reports `seq == 0`, `seq < asOfSeq`, `seq == asOfSeq` with a different `commitId`, or a `null` `commitId` (such as in synthetic mocks) while `asOfSeq > 0`
- **THEN** the projection safely resets (for `seq == 0`) or performs a full `scanMetadata(0, head.seq())` rebuild into fresh local collections and swaps atomically upon completion

#### Scenario: Mid-scan failure leaves prior projection state intact and retryable
- **WHEN** `scanMetadata(...)` throws `JournalException` partway through an incremental catch-up or full rebuild
- **THEN** the projection leaves its prior `(asOfSeq, commitId, orderedMessages, indexById)` completely unmodified so a subsequent call after the error resolves recovers cleanly

### Requirement: Indexed O(1) message lookup and bounded chronological slicing
`ThreadHistory.Projection` SHALL provide `O(1)` lookup by `messageId` and exclusive `beforeMessageId` anchor, and `O(k)` window slicing (`HistorySlice`) returning only the requested slice while reporting accurate `asOfSeq` and `totalMessages`.

#### Scenario: Exact messageId lookup returns MessageView with matching asOfSeq
- **WHEN** `advanceAndFindMessage(log, messageId)` is called for an existing ID vs an absent ID on a non-empty journal
- **THEN** it resolves the message in `O(1)` via the ID index and returns `MessageView(asOfSeq, msg)` on hit or `MessageView(asOfSeq, null)` on miss without copying the full transcript list

#### Scenario: Chronological slicing computes bounded window and totalMessages without copying full history
- **WHEN** `advanceAndSlice(log, limit, beforeMessageId)` is called with `beforeMessageId == null` or a valid earlier `beforeMessageId`
- **THEN** it resolves `endIndex` in `O(1)`, computes `windowStart = Math.max(0, endIndex - limit)`, and returns `HistorySlice(asOfSeq, totalMessages, windowStart, endIndex, messages)` containing only `[windowStart, endIndex)` while `totalMessages` reflects the full transcript size at `asOfSeq`

#### Scenario: Unknown beforeMessageId anchor reports negative endIndex while preserving asOfSeq
- **WHEN** `advanceAndSlice(log, limit, beforeMessageId)` is called with a non-null `beforeMessageId` that does not exist in the transcript
- **THEN** it returns `HistorySlice(asOfSeq, totalMessages, 0, -1, List.of())` so callers can distinguish empty threads (`asOfSeq == 0`) from missing anchors (`endIndex < 0`)

#### Scenario: Concurrent appends during reads preserve snapshot consistency
- **WHEN** a writer commits new batches concurrently while readers invoke `advanceAndSlice`, `advanceAndFindMessage`, and `advanceAndSnapshot` on a shared `Projection`
- **THEN** every returned `HistorySlice`, `MessageView`, and `Transcript` holds an `asOfSeq`, `totalMessages`, and message payload set belonging to one self-consistent committed prefix without throwing `ConcurrentModificationException`

### Requirement: Tail-bounded AtomicThreadJournal scans avoid full-journal bulk loading and double parsing
`AtomicThreadJournal.scan(after, through)` SHALL return immediately on empty ranges after head validation without segment I/O and SHALL walk only the reachable tail commits with single-pass JSON parsing when scanning small incremental tails (`after > 0` and `head.seq() - after <= 256`), while preserving all validation, external blob hydration, and checksum guarantees.

#### Scenario: Empty scan range performs zero segment reads or path listings
- **WHEN** `AtomicThreadJournal.scan(seq, seq)` (or `scanMetadata(seq, seq)`) is called for a valid `seq <= head.seq()`
- **THEN** the journal performs zero `listPaths`, `readAll`, or segment `read` calls and returns an empty `Iterable`

#### Scenario: Small incremental tail scan skips loadCommitSegments and parses each tail commit once
- **WHEN** `AtomicThreadJournal.scan(after, through)` is called with `after > 0` and `head.seq() - after <= 256` on a multi-commit journal
- **THEN** it does not call `storage.listPaths(...)` or `storage.readAll(...)`, reads each reachable tail commit along `head.commitId() -> parent` once, parses its JSON once, enforces sequence/cycle/missing-segment/SHA-256 integrity checks, hydrates external >64 KiB blobs via `hydrateAndVerify`, and supports repeated `iterator()` passes over the returned `Iterable`

#### Scenario: Full replay and large catch-up scans continue using bulk segment loading
- **WHEN** `AtomicThreadJournal.scan(after, through)` is called with `after == 0` or `head.seq() - after > 256`
- **THEN** it continues using `loadCommitSegments()` batch discovery/reads when supported by storage, falling back to per-segment reads when `listPaths` returns empty or throws `UnsupportedOperationException`/`JournalException`, with identical integrity checks via `hydrateAndVerify`

### Requirement: ThreadHistoryTool serves thread_history and thread_search from a bounded LRU projection cache
`ThreadHistoryTool` SHALL cache per-`ThreadKey` `ThreadHistory.Projection` instances in a thread-safe, bounded LRU cache (`DEFAULT_MAX_CACHED_THREADS = 64`, `DEFAULT_MAX_CACHED_MESSAGES = 50_000`), avoiding full-history rebuilds across repeated `thread_history` and `thread_search` invocations while keeping output payloads, budgets, and error contracts unchanged.

#### Scenario: Repeated and paginated thread_history and thread_search calls reuse and incrementally advance cached projections
- **WHEN** callers execute `thread_history(lastN)`, multi-page `thread_history(beforeMessageId)`, `thread_history(messageId)`, or multi-page `thread_search(..., offset)` across unchanged and newly appended threads
- **THEN** unchanged threads incur zero journal scans, newly appended threads scan only the delta events since the previous `asOfSeq`, and every JSON field (`asOfSeq`, `totalMessages`, `messages`, `hasMore`, `nextBeforeMessageId`, `truncated`, `omittedFromWindow`, `note`), character ceiling (`MAX_RESULT_CHARS`), and error payload matches full-replay behavior identically

#### Scenario: LRU cache enforces thread count, total message count, oversized thread, and empty thread bounds
- **WHEN** distinct threads exceed `maxCachedThreads`, cumulative messages exceed `maxCachedMessages`, a single thread exceeds `maxCachedMessages`, or a queried thread has `head.seq() == 0`
- **THEN** least-recently-used entries are evicted to stay within both ceilings, a single oversized thread still returns its complete valid response before being evicted from the cache, and empty/non-existent threads (`asOfSeq == 0`) are not retained

#### Scenario: Cache locking never blocks unrelated threads on slow journal I/O
- **WHEN** one thread experiences slow `ThreadJournal` reads during `thread_history` or `thread_search` while concurrent callers query other cached or uncached threads
- **THEN** `ThreadHistoryTool` releases the cache map lock prior to journal I/O and synchronizes only per-`Projection` instance, allowing unrelated threads to progress concurrently without corrupting LRU accounting

### Requirement: Isolation and ancestry
Queries SHALL isolate cached messages and reject a divergent native tail.
#### Scenario: Nested data changes after a query
- **WHEN** a caller mutates returned metadata, tool input or result metadata
- **THEN** subsequent hits and pages match a fresh replay at the same head
#### Scenario: Higher head on a different chain
- **WHEN** a native tail does not descend from the cached commit
- **THEN** rebuild the view before returning any messages
