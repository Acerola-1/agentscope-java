# Design

## Context

In AgentScope Java, native conversation history lives in an append-only `ThreadJournal` (`agentscope-core`), implemented by `AtomicThreadJournal` (for `InMemoryThreadJournalStore` and Harness `LocalJournalStorage` / `SqliteJournalStorage` / `StoreJournalStorage`) and `BackendThreadJournal` (for Durable execution).

Currently, every history read or keyword search rebuilds the full conversation from sequence 0:

1. `ThreadHistory.transcript(ThreadJournal)` walks `log.scanMetadata(0, log.head().seq())`, materializing `state/initialized` payloads and converting `message/user`, `message/assistant`, `tool/result`, and `run/output` events into `Msg` objects inside a newly allocated `LinkedHashMap<String, Msg>` (`run/output` calls `put(...)` to overwrite in place while retaining the original insertion slot; the other message events call `putIfAbsent(...)`), then returns `new Transcript(target, List.copyOf(messages.values()))`.
2. `ThreadHistoryTool` (`agentscope-harness`) calls `ThreadHistory.transcript(log)` on every `thread_history` invocation—whether reading `lastN = 20`, paging via `beforeMessageId`, or fetching a single `messageId`—and on every accessible thread during `thread_search` (including repeated pagination `offset` calls).
3. Below `ThreadHistory`, `AtomicThreadJournal.scan(after, through)` calls `loadCommitSegments()` up front to list and read **every** commit segment in the journal, even when `after == through` or `(head.seq() - after)` only covers a few recent commits. Furthermore, `scan(...)` parses each `Commit` JSON once when walking `head.commitId() -> parent` to validate sequence bounds and a second time via `readCommit(...)` inside the iterator.
4. Meanwhile, `AtomicThreadJournalTest` and `JournalReadOptimizationTest` verify strict integrity contracts: missing committed prefixes must fail closed with `JournalException`, external >64 KiB payload blobs must be hydrated and SHA-256 verified against `Commit.hash()`, and `ThreadJournalStore` readers must never acquire a writer or mutate the log.

## Goals / Non-Goals

**Goals:**
- Make repeated and incremental `thread_history` queries (`lastN`, `beforeMessageId`, `messageId`) and repeated/paginated `thread_search` scans `O(Δ)` on the journal and `O(1)` / `O(k)` in projection assembly, with zero redundant re-scans on unchanged heads.
- Preserve exact `ThreadHistory.transcript` semantics (`state/initialized`, `putIfAbsent` precedence, `run/output` in-place replacement preserving original insertion order, `totalMessages`, `hasMore`, `asOfSeq` consistency, and fail-closed integrity errors).
- Eliminate `loadCommitSegments()` full-journal reads and double `Commit` parsing in `AtomicThreadJournal.scan(after, through)` for empty ranges and small incremental tails (`after > 0 && (head.seq() - after) <= 256`) without altering on-disk commit naming or storage formats.
- Bound memory consumption in `ThreadHistoryTool` with a thread-safe LRU cache enforcing both thread count and total cached message ceilings, without holding the cache lock across journal I/O.

**Non-Goals:**
- Changing commit object paths (`commits/<sha256(batchId)>.json`) — reserved to avoid overlapping open PR `#4085`.
- Modifying `BaseStore` / `StoreJournalStorage` batch listing or reads — reserved to avoid overlapping open PR `#4744`.
- Altering `KeywordMatcher` or `thread_search` text-field extraction rules — reserved to avoid overlapping open PR `#4129`.
- Skipping blob hydration or SHA-256 verification in `AtomicThreadJournal.scanMetadata(...)`, because `Commit.hash()` is computed over hydrated events (`AtomicThreadJournal.java:193`).
- Persisting external projection files/tables (sidecar files or Durable `RecordStore` tables, tracked in `#4823` / `#4840`) or implementing a cross-session full-text search index SPI (e.g., SQLite FTS5 — deferred to a separate follow-up PR).

## Decisions

### Decision 1: Back `ThreadHistory.Projection` with `(ArrayList<Msg>, HashMap<String, Integer>)`

- **Choice**: Add two immutable result records and a stateful `Projection` class inside `ThreadHistory`:
  - `public record MessageView(long asOfSeq, Msg message) {}`
  - `public record HistorySlice(long asOfSeq, int totalMessages, int windowStart, int endIndex, List<Msg> messages) {}`
  - `public static final class Projection` backed by:
    - `private final List<Msg> orderedMessages = new ArrayList<>();`
    - `private final Map<String, Integer> indexById = new HashMap<>();`
    - `private long asOfSeq;`
    - `private String commitId;`
  - Extract a shared folding helper for `(boolean overwrite, Msg msg)` used by both `Projection` and `ThreadHistory.transcript(ThreadJournal)`:
    - Look up `Integer existing = indexById.get(msg.getId())`.
    - If `overwrite` (`"run/output"`): if `existing != null`, execute `orderedMessages.set(existing, msg)`; otherwise `indexById.put(msg.getId(), orderedMessages.size()); orderedMessages.add(msg);`.
    - Else (`putIfAbsent` semantics for `state/initialized`, `message/user`, `message/assistant`, `tool/result`): if `existing == null`, `indexById.put(msg.getId(), orderedMessages.size()); orderedMessages.add(msg);`.
    - Note: `HashMap` supports `null` keys identically to `LinkedHashMap`, preserving exact behavior if a synthetic test `Msg` ever lacks an ID.
  - Expose query methods on `Projection`:
    - `findMessage(String messageId)` -> `O(1)` lookup in `indexById` / `orderedMessages.get(index)`, returning `MessageView(asOfSeq, msgOrNull)`.
    - `slice(int limit, String beforeMessageId)` -> `O(1)` lookup for `endIndex` (`orderedMessages.size()` when `beforeMessageId == null`, or `indexById.get(beforeMessageId)` when non-null). When an explicit `beforeMessageId` is absent, return `new HistorySlice(asOfSeq, orderedMessages.size(), 0, -1, List.of())` (`endIndex < 0` sentinel while still carrying `asOfSeq` so empty threads report `"Thread not found"` before anchor checks). Otherwise compute `windowStart = Math.max(0, endIndex - limit)` and return `new HistorySlice(asOfSeq, orderedMessages.size(), windowStart, endIndex, List.copyOf(orderedMessages.subList(windowStart, endIndex)))`.
    - `snapshot()` -> `new Transcript(asOfSeq, List.copyOf(orderedMessages))`.
  - Hoist `Set.of("message/user", "message/assistant", "tool/result", "run/output")` in `ThreadHistory.messages(...)` into `private static final Set<String> MESSAGE_EVENT_TYPES` so repeated event checks do not allocate a new `Set` per event.
  - Delegate `ThreadHistory.transcript(ThreadJournal log)` through the shared projection/folding path so only one implementation defines transcript semantics.
- **Rationale**: `LinkedHashMap` gives `O(1)` ID lookup and insertion-order iteration, but **cannot** jump to the last `N` messages or slice `[windowStart, endIndex)` before an anchor in `O(1)` without first copying all `values()` into a list. Pairing `ArrayList<Msg>` with `HashMap<String, Integer>` keeps 100% behavioral parity with `LinkedHashMap` while making tail slicing, anchor resolution, and single-message retrieval `O(1)` / `O(k)`.
- **Alternative rejected**: Reverse-scanning `ThreadJournal` from `head` without maintaining an incremental projection. Rejected because `run/output` overwrites preserve the earlier insertion slot, `putIfAbsent` requires knowing whether an ID already appeared earlier, `state/initialized` can unpack arbitrary historical batches, and `thread_history` requires exact `totalMessages`.

### Decision 2: Head `(seq, commitId)` validation, atomic staged `advance(ThreadJournal)`, and per-`Projection` synchronization

- **Choice**: All mutating and reading methods on `ThreadHistory.Projection` (`advance`, `advanceAndFindMessage`, `advanceAndSlice`, `advanceAndSnapshot`, `findMessage`, `slice`, `snapshot`, `asOfSeq`, `totalMessages`) are `synchronized` on the `Projection` instance, and always read `ThreadJournal.Head head = log.head()` once at entry:
  1. **`head.seq() == 0`**: Clear `orderedMessages` and `indexById`, set `asOfSeq = 0`, `commitId = null`, and return immediately (0 scans).
  2. **Unchanged head fast hit** (`head.seq() == asOfSeq && commitId != null && commitId.equals(head.commitId())`): Return immediately without scanning `log` (`epoch`, `owner`, and `leaseUntil` can change on lease acquire/renew/release without altering committed events, whereas `commitId` identifies the committed chain in both `AtomicThreadJournal` and `BackendThreadJournal`).
  3. **Incremental delta catch-up** (`head.seq() > asOfSeq && (asOfSeq == 0 || (commitId != null && head.commitId() != null))`):
     - Scan `log.scanMetadata(asOfSeq, head.seq())`.
     - Stage extracted `(boolean overwrite, Msg msg)` entries into a local `ArrayList<PendingMessage>` during iteration; do **not** mutate `orderedMessages`, `indexById`, `asOfSeq`, or `commitId` until the scan finishes without exception.
     - Once the loop completes cleanly, fold `staged` into `orderedMessages`/`indexById` and commit `asOfSeq = head.seq()` and `commitId = head.commitId()`.
  4. **Safe full rebuild fallback** (when `head.seq() < asOfSeq`, `head.seq() == asOfSeq` with differing `commitId`, or when either stored or observed `commitId == null` as in synthetic test mocks):
     - Scan `log.scanMetadata(0, head.seq())` into fresh local `ArrayList<Msg>` and `HashMap<String, Integer>` structures.
     - Only after the scan finishes cleanly, replace `orderedMessages` and `indexById` contents and set `asOfSeq = head.seq()`, `commitId = head.commitId()`.
- **Rationale**:
  - Staging into local structures before applying guarantees **failure atomicity**: if a transient `JournalException` or malformed segment aborts `scanMetadata(...)` mid-way, the cached projection never becomes partially applied or advances `asOfSeq` past unvalidated events, and the next call retries cleanly.
  - Combined `advanceAndFindMessage`, `advanceAndSlice`, and `advanceAndSnapshot` methods guarantee under `synchronized` that `(asOfSeq, totalMessages, messages)` returned to callers correspond to the exact same `head` observation even if a concurrent writer commits while queries execute.
  - Checking non-null `commitId` protects against synthetic `ThreadJournal` mocks that keep `commitId == null` or reset sequences in tests.
- **Alternative rejected**: Updating `orderedMessages` inline during iteration, which would leave stale partial mutations with an out-of-sync `asOfSeq` if an exception occurred mid-scan.

### Decision 3: `AtomicThreadJournal.scan(after, through)` empty fast path and tail-bounded single-parse walk

- **Choice**: Optimize `AtomicThreadJournal.scan(long after, long through)` (`agentscope-core`) while keeping `scan(...)` and `scanMetadata(...)` signatures, validation rules, and on-disk paths untouched:
  1. Preserve existing bounds validation (`if (after < 0 || through < after || through > head.seq()) throw new IllegalArgumentException("Invalid committed prefix");`).
  2. **Empty range fast path**: If `after == through`, return `List.of()` immediately with a head validation read and zero segment reads or listings.
  3. **Tail-bounded direct walk**: Define `private static final long TAIL_DIRECT_SCAN_EVENTS = 256;`. When `after > 0 && (head.seq() - after) <= TAIL_DIRECT_SCAN_EVENTS`:
     - Skip `loadCommitSegments()` completely so incremental catches (e.g., `(9980, 10000]`) never list or read the entire commit directory.
     - Walk backward from `head.commitId()` along `commit.parent()` using `committedSegment(id, null)` (`storage.read(...)`), performing the exact same cycle (`seen`), missing-segment, empty-events, `lastSeq`, `firstSeq`, and incomplete-chain validations.
     - Retain parsed `Commit` objects with `commit.firstSeq() <= through` in an `ArrayDeque<Commit>` (via `addFirst`).
     - In the returned `Iterable<JournalEvent>`, each iterator walks that `ArrayDeque<Commit>` and calls a shared helper `private Commit hydrateAndVerify(Commit c)` directly without re-reading or re-parsing the commit JSON a second time. (Note: `hydrateAndVerify` returns a hydrated `Commit` without mutating the `ArrayDeque`, so repeated calls to `iterable.iterator()` remain idempotent.)
  4. **Bulk-load fallback path** (`after == 0 || (head.seq() - after) > TAIL_DIRECT_SCAN_EVENTS`):
     - Keep `loadCommitSegments()`, walk `ids` as before, and reuse `hydrateAndVerify(Commit)` inside `readCommit(...)` so hydration + SHA-256 verification live in one shared helper with zero duplicated code.
- **Rationale**:
  - Without this fix, incremental projection calls like `scanMetadata(10_000, 10_020)` on `AtomicThreadJournal` would still fetch and parse all 10,000 historical commits via `loadCommitSegments()`.
  - Keeping `TAIL_DIRECT_SCAN_EVENTS = 256` ensures small tail deltas perform `O(tail_commits)` reads while large cold replays (`after == 0`) on SQLite/remote stores still benefit from `readAll(...)` batching.
  - Preserving `hydrateAndVerify(Commit)` keeps external >64 KiB blob verification and `Commit.hash()` checksum checks 100% intact (skipping blob reads is explicitly out of scope because `Commit.hash()` hashes hydrated events).
- **Alternative rejected**: Changing commit file names to sequence-padded keys (conflicts with open PR `#4085`) or keeping parsed commits in memory for full `after == 0` scans (risks retaining all commit payloads simultaneously instead of streaming segment by segment).

### Decision 4: Bounded LRU `ProjectionCache` in `ThreadHistoryTool`

- **Choice**: Introduce a lightweight thread-safe LRU projection cache inside `ThreadHistoryTool`:
  - Constants & constructors:
    - `static final int DEFAULT_MAX_CACHED_THREADS = 64;`
    - `static final int DEFAULT_MAX_CACHED_MESSAGES = 50_000;`
    - Keep existing public constructors `ThreadHistoryTool(WorkspaceManager)` and `ThreadHistoryTool(ThreadJournalStore)` delegating to defaults.
    - Add a package-private constructor `ThreadHistoryTool(ThreadJournalStore store, int maxCachedThreads, int maxCachedMessages)` (validating `>= 1` or clear bounds) for deterministic unit testing of both thread-count and message-count eviction.
  - Cache key and entry state:
    - Key by `ThreadKey` (`userId`, `agentId`, `sessionId`, `threadId`), using `key` built consistently in both `threadSearch` and `threadHistory` (`new ThreadKey(normalizeUser(rc.getUserId()), ...)` — note `ThreadKey`'s compact constructor already normalizes blank `userId` to `null`).
    - Each `CacheEntry` holds `(ThreadHistory.Projection projection, int accountedMessages)` where `accountedMessages` tracks that entry's contribution to `totalCachedMessages` under `cacheLock`.
    - `LinkedHashMap<ThreadKey, CacheEntry>(16, 0.75f, true)` (access-order LRU) protected by `private final Object cacheLock = new Object()`.
  - Lock ordering & I/O isolation:
    - Acquire `cacheLock` briefly to obtain or insert the `CacheEntry` for `key`.
    - Release `cacheLock` **before** calling `entry.projection.advanceAndFindMessage(...)`, `advanceAndSlice(...)`, or `advanceAndSnapshot(...)` (which runs journal I/O under `entry.projection`'s per-thread monitor).
    - Re-acquire `cacheLock` briefly after the query completes:
      - If `asOfSeq == 0` (non-existent/empty thread) or `totalMessages > maxCachedMessages` (single oversized thread): remove `key` from cache (if pointing to the same `CacheEntry`), decrement `totalCachedMessages`, and **still return** the just-computed result to the caller.
      - Otherwise: update `entry.accountedMessages` and `totalCachedMessages`, promote/ensure entry presence, and evict eldest entries (never evicting `key` itself) while `cache.size() > maxCachedThreads || totalCachedMessages > maxCachedMessages`.
  - Mapping `ThreadHistoryTool.threadHistory` onto `HistorySlice` and `MessageView`:
    - When `messageId != null && !messageId.isBlank()`:
      - Call `MessageView view = advanceAndFindMessage(key, log, messageId)`.
      - If `view.asOfSeq() == 0`, return existing `"Thread not found..."` error (keeping `head.seq() == 0` parity).
      - If `view.message() == null`, return existing `"Message not found..."` error.
      - Else return `asOfSeq` + `message` JSON.
    - Otherwise (`lastN` / `beforeMessageId`):
      - `int limit = positiveLimit(lastN, 20);`
      - Call `HistorySlice slice = advanceAndSlice(key, log, limit, beforeMessageId)`.
      - If `slice.asOfSeq() == 0`, return existing `"Thread not found..."` error.
      - If `slice.endIndex() < 0` (non-null `beforeMessageId` anchor not found), return existing `"Anchor not found in this Thread..."` error.
      - Iterate `for (int i = slice.messages().size() - 1; i >= 0; i--)` with `int globalIndex = slice.windowStart() + i`, preserving `bounded(...)`, `MAX_RESULT_CHARS`, `TRAILER_RESERVE`, `historyPage(slice.asOfSeq(), slice.totalMessages(), selected, globalIndex, slice.windowStart())`, and `oversizedIdentity(...)` identically.
  - `threadSearch`:
    - Replace `ThreadHistory.transcript(store.open(key, sessionContext))` on line 183 with `cachedSnapshot(key, store.open(key, sessionContext))`, keeping the `KeywordMatcher` loop, result budget, and truncation trailer logic completely untouched so PR `#4129` stays conflict-free.
  - Note on `head.seq() == 0` check: `ThreadHistoryTool.threadHistory` previously called `log.head().seq() == 0` before calling `ThreadHistory.transcript(log)` (making 2 `head()` calls). Routing through `Projection` checks `log.head()` once and preserves `"Thread not found"` whenever `asOfSeq == 0`. (Wait: note in `ThreadHistoryTool` lines 390-402, if `beforeMessageId` is invalid and `head().seq() == 0`, line 390 triggers `"Thread not found"` before checking `beforeMessageId` — checking `asOfSeq == 0` before `endIndex < 0` preserves that exact order!)
- **Rationale**:
  - Keeping journal I/O outside `cacheLock` guarantees a slow remote database read on session A never stalls cache hits or reads on session B.
  - Enforcing both `maxCachedThreads` and `maxCachedMessages` prevents one runaway 200,000-message thread from exhausting JVM heap or evicting every other active session unnecessarily.
  - Storing `Projection` inside `ThreadHistoryTool` keeps `ThreadJournalStore` stateless and respects `ThreadJournalStore`'s read-only contract without requiring persistent storage migrations.
- **Alternative rejected**: Adding a JVM-global static cache (causes cross-instance/tenant memory leaks and violates `AGENTS.md` guidance against shared mutable state outside explicit scoped instances) or using external caching dependencies like Caffeine (violates zero-new-dependencies / simplicity guidelines).

## Change Matrix

Target worktree: `/tmp/agentscope-java-incremental-thread-history` (branch `perf/incremental-thread-history-projection`, based on `upstream/main`).

| Artifact | Action | Change Summary |
| --- | --- | --- |
| `agentscope-core/src/main/java/io/agentscope/core/journal/ThreadHistory.java` | Modified | Hoist `MESSAGE_EVENT_TYPES`, add `MessageView` & `HistorySlice` records, add thread-safe incremental `Projection` with staged `advance(ThreadJournal)`, `findMessage`, `slice`, `snapshot`, and shared folding helper used by `transcript(ThreadJournal)` |
| `agentscope-core/src/main/java/io/agentscope/core/journal/AtomicThreadJournal.java` | Modified | Add `after == through` fast path and `TAIL_DIRECT_SCAN_EVENTS = 256` single-parse tail scan in `scan(after, through)`; extract shared `hydrateAndVerify(Commit)` helper |
| `agentscope-core/src/test/java/io/agentscope/core/journal/ThreadHistoryProjectionTest.java` | Added | Unit & concurrency tests: semantic equivalence vs full replay (`state/initialized`, `run/output` in-place replacement, `putIfAbsent`), 0-scan unchanged hit (including `epoch` changes), incremental delta catch-up, reset/changed/`null` `commitId` fallback, scan failure atomicity, `O(1)` lookup & `slice`, and concurrent append consistency |
| `agentscope-core/src/test/java/io/agentscope/core/journal/AtomicThreadJournalTest.java` | Modified | Unit tests verifying `scan(seq, seq)` triggers 0 segment reads, incremental tail `scan(after, through)` (`<= 256`) avoids `listPaths`/`readAll`, reads each tail commit once, supports repeated iterator passes, verifies blobs/checksums, and falls back to bulk load for `> 256` or `after == 0` |
| `agentscope-harness/src/main/java/io/agentscope/harness/agent/tool/ThreadHistoryTool.java` | Modified | Add bounded LRU `ProjectionCache` (`DEFAULT_MAX_CACHED_THREADS = 64`, `DEFAULT_MAX_CACHED_MESSAGES = 50_000`, package-private test constructor), serve `threadHistory` via `MessageView` / `HistorySlice` and `threadSearch` via cached `Transcript`, keep I/O outside `cacheLock` |
| `agentscope-harness/src/test/java/io/agentscope/harness/agent/tool/ThreadHistoryToolIncrementalTest.java` | Added | Regression tests: parity with full replay across `lastN` / `beforeMessageId` / `messageId` / `thread_search` pagination, incremental read count bounds via `spy(ThreadJournalStore)` + `LocalJournalStorage`, LRU eviction by thread count and total message count, oversized-thread self-eviction, empty-thread eviction, and multi-threaded concurrency safety |
| `~/agentscope-3/docs/incremental-thread-history-projection-benchmark.md` | Added (outside repo) | Reproducible Java 17 before/after benchmark report (100 / 1,000 / 10,000 messages across cold, warm hit, `+20` incremental append, `messageId`, and 5-page `beforeMessageId` walk on `InMemoryThreadJournalStore` and `LocalJournalStorage`) |

## Verification & Benchmark Plan

- **Parallel-safe tests**: Keep all new tests isolated with `@TempDir` / fresh stores and zero global static state mutations so `mvn -T1C` parallel Surefire runs stay deterministic. Verify incremental I/O bounds using Mockito `spy(ThreadJournal)` / `AtomicJournalStorage` call counters (asserting exact call counts for `head()`, `scanMetadata(...)`, `listPaths(...)`, `read(...)`, and `readAll(...)`).
- **Benchmark harness**: Run an isolated Java 17 benchmark driver against unpatched `upstream/main` and patched `perf/incremental-thread-history-projection`, measuring wall-clock latency (median after warmup) and `com.sun.management.ThreadMXBean.getThreadAllocatedBytes` at `100`, `1,000`, and `10,000` messages (256-char messages, plus `run/output` overwrite cases) across:
  1. Cold `thread_history(lastN=20)`
  2. Warm repeat `thread_history(lastN=20)` (unchanged head)
  3. Incremental `thread_history(lastN=20)` after `+20` appended messages
  4. `thread_history(messageId=...)` lookup
  5. 5-page `beforeMessageId` pagination walk
  covering both `InMemoryThreadJournalStore` and `LocalJournalStorage` (POSIX local disk). Save full methodology and before/after tables outside the repository under `~/agentscope-3/docs/incremental-thread-history-projection-benchmark.md`.
- **Maven & format gates**:
  - Targeted tests: `mvn -T1C -pl agentscope-core,agentscope-harness -am -Dtest=ThreadHistoryProjectionTest,AtomicThreadJournalTest,JournalReadOptimizationTest,ReActThreadJournalTest,ThreadTranscriptExportTest,ThreadHistoryToolIncrementalTest,SessionSearchToolCeilingTest,KeywordSearchModesTest test`
  - Module formatting & tests: `mvn -T1C -pl agentscope-core,agentscope-harness -am spotless:check test`
  - Patch hygiene: `git diff --check`
  - Full repository verification before PR submission: `mvn -B -T1C clean verify`

## Risks / Trade-offs

- **Cold-start first query remains `O(N)`** -> Intentional for this scope; persistent materialized projection files/tables depend on storage convergence tracked in `#4823` and `#4840`. Adding in-memory incremental projections now turns all subsequent `thread_history` pagination, `messageId` expansion, warm `thread_search` pagination, and turn-over-turn `lastN` reads into `O(1)` / `O(Δ)` with zero schema or compatibility risk.
- **Durable `BackendThreadJournal` gain applies within the same `ThreadHistoryTool` cache lifecycle** -> When `ThreadHistoryTool` holds the cache across repeated tool calls within a Turn/host process, `BackendThreadJournal` benefits immediately from incremental `(asOfSeq, head.seq()]` scans; cross-worker cold starts wait for persistent projections in follow-up work.
- **Tail scan threshold (`TAIL_DIRECT_SCAN_EVENTS = 256`)** -> When a single incremental catch-up spans `<= 256` events (typical 1–20 turns), direct `head -> parent` single-parse traversal avoids full-directory `listPaths` + `readAll`; larger catch-ups (`> 256` events) automatically fall back to `loadCommitSegments()` batching so SQLite/remote `readAll` stores do not pay hundreds of sequential single-segment RTTs.
- **In-memory footprint of cached `Msg` objects** -> Bounded explicitly by `DEFAULT_MAX_CACHED_THREADS = 64` and `DEFAULT_MAX_CACHED_MESSAGES = 50_000` (with single-thread overflow self-eviction after serving).

## Review decisions
- Copy only returned messages through the journal JSON codec, including nested values. A one-shot transcript owns its data. A search holds a stable list of references privately and exposes content JSON and detached matches.
- Reuse the native scan's parent at the cached sequence boundary to reject divergent tails without extra segment reads. A store exposing a cache scope must distinguish replaced streams that reuse commit identities. Opaque stores bypass caching.
- Verify memory behaviour with a large-message fixture and measure warm reads separately from cold replay.
