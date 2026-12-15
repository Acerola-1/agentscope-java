# Tasks

## 1. Recovery
- [x] 1.1 Persist a bounded recovery point at eligible native boundaries and verify its authoritative checkpoint and suffix before use.
- [x] 1.2 Integrate with startup and inspection while retaining full observer and fallback paths. Verify parity and failure handling with regression tests.
## 2. Validation
- [x] 2.1 Verify restart, IO, write overhead and SQL counts. Update English and Chinese dev documentation.
- [x] 2.2 Run formatting, module and repository verification, docs checks and inspect the diff against main.

## 3. Review follow-up for 7c19e6a26
- [x] 3.1 Reproduce AR-01 with NON_EMPTY and AR-02 with reused boundary identities before changing production code.
- [x] 3.2 AR-01 Preserve empty identity sets and reject incomplete hints before using them.
- [x] 3.3 AR-02 Verify parent and content at the boundary. Check message and run identity, unknown outcomes and full recovery parity.
- [x] 3.4 Recheck SQLite IO and writes, module and repository checks, bilingual guides and local diffs.
