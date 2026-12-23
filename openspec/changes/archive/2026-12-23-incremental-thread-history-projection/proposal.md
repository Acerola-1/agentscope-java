# Proposal

## Why

As AgentScope Java adopts long-running Durable executions spanning days and tens of thousands of journal events, reading conversation history via `ThreadHistory` and `ThreadHistoryTool` becomes an `O(total_events)` bottleneck on every invocation:

1. **`ThreadHistory.transcript(ThreadJournal)` always replays from sequence 0** ([ThreadHistory.java#L31-L41](agentscope-core/src/main/java/io/agentscope/core/journal/ThreadHistory.java#L31-L41)): every call scans `log.scanMetadata(0, head.seq())`, extracts and converts messages from every historical event, inserts all of them into a fresh `LinkedHashMap<String, Msg>`, and allocates an immutable copy of the entire message list.
2. **`ThreadHistoryTool` discards the rebuilt transcript after every single query** ([ThreadHistoryTool.java](agentscope-harness/src/main/java/io/agentscope/harness/agent/tool/ThreadHistoryTool.java)):
   - `thread_history(lastN=20)` rebuilds the full transcript just to take the tail slice (L403-L476).
   - `thread_history(beforeMessageId=...)` rebuilds the full transcript again on every page turn and linearly scans for the anchor ID (L429-L444).
   - `thread_history(messageId=...)` rebuilds the full transcript and linearly streams through all messages for a single message (L405-L427).
   - `thread_search(...)` rebuilds every accessible thread's full transcript from sequence 0 on every search and every pagination `offset` (L177-L217).
3. **Underlying journal scan amplification compounds the cost**:
   - In `AtomicThreadJournal.scan(after, through)` ([AtomicThreadJournal.java#L338-L396](agentscope-core/src/main/java/io/agentscope/core/journal/AtomicThreadJournal.java#L338-L396)), calling `loadCommitSegments()` unconditionally lists and batch-reads every committed segment in the entire journal—even when `after == through` or when reading only a small incremental tail (`after > 0`). It also deserializes every reachable `Commit` twice (once to verify chain continuity and a second time inside `readCommit(...)`).
   - In Durable mode, `BackendThreadJournal` inherits default 256-event paged `scanMetadata(0, target)`, turning a 50,000-event history read into ~200 sequential RPC/DB range queries (`context.journal(after, 256)`).
4. **Why naive reverse scanning is unsafe**:
   - `run/output` events overwrite an existing `Msg` **in place** while preserving its original `LinkedHashMap` insertion slot (`messages.put(msg.getId(), msg)`), whereas `message/user`, `message/assistant`, `tool/result`, and `state/initialized` obey `putIfAbsent`. Scanning only the last `N` events backward misorders updated messages and misses prior duplicates.
   - `state/initialized` unpacks a whole baseline `AgentState` context (potentially many messages) inside a single event.
   - `thread_history` is contractually required to return exact `totalMessages` and `hasMore` alongside `asOfSeq` snapshot consistency across concurrent appends.

## What Changes

- **Incremental transcript projection (`agentscope-core`)**:
  - Add immutable query result records `ThreadHistory.MessageView(long asOfSeq, Msg message)` and `ThreadHistory.HistorySlice(long asOfSeq, int totalMessages, int windowStart, int endIndex, List<Msg> messages)`.
  - Add thread-safe `ThreadHistory.Projection` backed by `ArrayList<Msg>` + `HashMap<String, Integer>` (`id -> index`), `asOfSeq`, and `commitId`:
    - Supports atomic staged `advance(ThreadJournal)` with 0-scan cache hit on unchanged `(seq, commitId)`, incremental `(asOfSeq, target]` catch-up when `head.seq() > asOfSeq` with non-null matching lineage, and safe full rebuild on reset, changed `commitId`, or synthetic `commitId == null`.
    - Supports `O(1)` `findMessage(String)` and `beforeMessageId` anchor lookup, and `O(k)` `slice(int limit, String beforeMessageId)` copying only the requested `[windowStart, endIndex)` slice while keeping exact `totalMessages`.
  - Hoist `MESSAGE_EVENT_TYPES` into a `private static final Set<String>` and share the exact same event-folding logic with `ThreadHistory.transcript(ThreadJournal)`.
- **Tail-bounded scan without format changes (`agentscope-core`)**:
  - Update `AtomicThreadJournal.scan(after, through)` with a zero-segment-read fast path when `after == through`.
  - When `after > 0 && (head.seq() - after) <= 256`, walk `head.commitId() -> parent` directly without calling `loadCommitSegments()`, retaining parsed `Commit` records in `ArrayDeque<Commit>` so each tail commit is read and JSON-parsed once rather than twice, and extract a shared `hydrateAndVerify(Commit)` helper to preserve external payload blob hydration and SHA-256 checksum validation identically.
- **Bounded LRU projection cache (`agentscope-harness`)**:
  - Add a bounded, thread-safe LRU projection cache in `ThreadHistoryTool` (default `MAX_CACHED_THREADS = 64`, `MAX_CACHED_MESSAGES = 50_000`, plus a package-private constructor override for deterministic unit tests) keyed by `ThreadKey`.
  - Lock only the cache map briefly during lookup/LRU maintenance (`cacheLock`), running all journal I/O outside `cacheLock` under each `Projection`'s own monitor so unrelated threads never contend.
  - Serve `thread_history` (`messageId`, `lastN`, `beforeMessageId`) through `findMessage` and `slice` without copying the full history list; evict cache entries when `head.seq() == 0` or when a single thread exceeds `maxCachedMessages` after serving its result.
  - Reuse the cached projection in `thread_search` via `snapshot(...)` so repeated searches and pagination offsets avoid rebuilding unchanged threads.
- **Tests & Benchmark**:
  - Add unit, failure-atomicity, concurrency, tail-scan, and LRU eviction tests in `agentscope-core` (`ThreadHistoryProjectionTest`, `AtomicThreadJournalTest`) and `agentscope-harness` (`ThreadHistoryToolIncrementalTest`), while keeping existing suites passing.
  - Record reproducible Java 17 before/after latency and `ThreadMXBean` memory allocation benchmarks (100 / 1,000 / 10,000 messages on `InMemoryThreadJournalStore` and `LocalJournalStorage`) outside the source repository under `~/agentscope-3/docs/incremental-thread-history-projection-benchmark.md` (per `AGENTS.md`).
- **Out of Scope**:
  - Changing commit segment naming (`commits/<sha256(batchId)>.json`) — avoids overlap with open PR `#4085`.
  - Adding `BaseStore.listKeys` / `getMany` — avoids overlap with open PR `#4744` (`#3996` / `#4051`).
  - Changing `KeywordMatcher` or `thread_search` text-extraction matching rules — avoids overlap with open PR `#4129`.
  - Skipping external blob hydration or SHA-256 checksum verification in `AtomicThreadJournal.scanMetadata(...)` (`Commit.hash()` is computed over hydrated events, so skipping blobs would compromise integrity verification).
  - Adding persistent sidecar projection files, Durable `RecordStore` reverse-scan/index schema changes (tracked in `#4823` / `#4840`), or an optional cross-session full-text search index SPI (e.g., SQLite FTS5 / pluggable FTS index — future follow-up PR).
  - Updating user-facing docs under `docs/` unless public API contracts change (all existing `ThreadHistory.transcript`, `thread_history`, `thread_search`, and `thread_list` external signatures, JSON payloads, and semantics remain 100% backward-compatible).

## Capabilities

### New Capabilities
- `incremental-thread-history-projection`: Incremental, `asOfSeq`-consistent thread history projection with `O(1)` ID/anchor lookup, `O(k)` window slicing, tail-bounded single-parse `AtomicThreadJournal` scans, and bounded LRU projection caching in `ThreadHistoryTool`.

### Modified Capabilities
<!-- No existing OpenSpec capability specs exist in openspec/specs/ for thread history or journal scans. -->

## Impact

- **Target branch / worktree**: Isolated git worktree `/tmp/agentscope-java-incremental-thread-history` on branch `perf/incremental-thread-history-projection` based on `upstream/main` (`2.1.0-SNAPSHOT`); suggested PR title: `perf(core,harness): maintain incremental thread history projections and tail-bounded journal reads`.
- **Modules modified**: `agentscope-core` (`ThreadHistory`, `AtomicThreadJournal`, plus tests) and `agentscope-harness` (`ThreadHistoryTool`, plus tests).
- **APIs & Compatibility**: Backward-compatible; existing `ThreadHistory.transcript(ThreadJournal)`, `ThreadHistory.Transcript`, `ThreadJournal`, `ThreadJournalStore`, and `ThreadHistoryTool` MCP/tool schemas, JSON shapes, truncation/budget behavior, and concurrency isolation remain unchanged. Java 17 compatible with no preview features or switch pattern matching.
- **Dependencies**: None added.

## Review update
Detach public query results, preserve bounded search reads and check native commit ancestry on append. Document projection ownership, stable storage scope and reset handling. The head read for range validation remains required.
