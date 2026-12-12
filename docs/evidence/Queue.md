# Queue pagination and local measurements

## API behavior

The authenticated `GET /cases` response contains independent `cases` and `pending` arrays. `limit` applies to each array, defaults to 25 and accepts 1–100. Each array gets one lookahead row. If another page exists, pass the returned `nextCaseCursor` as `caseCursor` or `nextPendingCursor` as `pendingCursor`. A missing output cursor means that list has ended. The empty response is exactly `{"cases":[],"pending":[]}`.

Omitting an input cursor starts that list at the beginning. Keep the current cursor for the other list to leave its position unchanged, and save earlier cursors for backward navigation. Each response uses one read-only REPEATABLE READ transaction. Subsequent requests see a new snapshot. Entries added ahead of an anchor appear when the reviewer returns to the first page. Ownership and decision changes keep the same sort keys.

| List | Order | Anchor | Index |
| --- | --- | --- | --- |
| Cases | Creation time descending, case ID ascending | Case ID | `investigations_workspace_queue` |
| Pending | Import time descending, report ID then provider key ascending | Report ID and provider key | `pending_workspace_queue` |

[QueueReader](../../src/main/java/dev/recondesk/QueueReader.java) uses URL-safe Base64 as a transport encoding. Tokens contain identifiers already visible to the reviewer. The server obtains the exact timestamp from a row in the authenticated workspace. A missing, foreign, malformed or wrong-list anchor returns 400. Each seek splits the timestamp tie and the earlier timestamps into disjoint indexed ranges. PostgreSQL merges at most two bounded results. Neither query counts the entire queue.

## Migration and tradeoff

[V3](../../src/main/resources/db/migration/V3__workspace_queue.sql) matches the rehearsed case index byte for byte. [V4](../../src/main/resources/db/migration/V4__pending_queue.sql) backfills an append-only table containing the report fields needed for each pending key. The insert trigger populates it inside the same import transaction, including for the old writer. This adds storage and write cost, and the backfill blocks pending inserts until the migration commits. The benefit is bounded reads even when many reports have no pending keys.

The first upgrade test found that a writer using a different schema search path could leave a new entry out of the list. The function now uses the migration's schema search path and rejects a missing report. The regression checks both the pre-upgrade row and the new row. Another test forces the queue insert to fail and checks that no report, pending key or queue row commits.

## Reproduce

From the repository root with Java 21 and Docker, run the focused suite. [QueueTest](../../src/test/java/dev/recondesk/QueueTest.java) also runs in normal Maven verification. [QueueBenchmark](../../src/test/java/dev/recondesk/QueueBenchmark.java) is selected explicitly. The tests create their own PostgreSQL containers and use no demo credentials.

```sh
cmp ops/rehearsal/V3__workspace_queue.sql src/main/resources/db/migration/V3__workspace_queue.sql
./mvnw -B -Dtest=QueueTest,QueueBenchmark,ImportTest test
```

The [fixture](../../ops/queue/fixture.sql) inserts deterministic storage rows directly. Its dummy report bytes are unsuitable for matcher or import testing. Each of four tables has 120,000 rows, with 100,000 per list in the measured workspace and 20,000 in a second workspace. Timestamps repeat in groups of 5,000. Four of every five reports have no pending keys, and every fifth has five. The benchmark runs ANALYZE, then compares a page after row 94,975 using OFFSET and a cursor on the same indexed data. The first 25 rows tie with the anchor time and the lookahead crosses to an earlier time.

## Local result on 2026-12-12

The RC2 run passed **12/12** in 41.943 seconds with zero skips, including five queue tests, six import tests and one benchmark. A temporary copy of the combined Java 21 service ran against PostgreSQL 18.6 in Testcontainers. Flyway applied all five migrations, including [V5](../../src/main/resources/db/migration/V5__review_outbox.sql). The separate upgrade check exercised V3 to V4 in its own schema. Maven ran offline with a populated dependency cache.

The database was isolated. The host was shared and other service tests could run concurrently. No CPU or disk capacity was reserved. The benchmark used a single client with no concurrent writers or active Kafka relay. The [full plans and measured output](../../ops/queue/plans.txt) separate server execution times from the wall-clock results below.

Each path has five warm-ups followed by 31 sequential timed samples. The table shows nearest-rank percentiles. JDBC times include retrieving the rows into maps and, for keyset pages, looking up the anchor timestamp in the selected workspace. The timed comparison assumes a cursor from the previous page. Finding that cursor by offset for the benchmark setup is outside the measurement. Each pair alternates its execution order. All 26 returned rows had to match the OFFSET control in the same order, including lookahead.

| Deep page, milliseconds | OFFSET p50 | OFFSET p95 | Cursor p50 | Cursor p95 |
| --- | ---: | ---: | ---: | ---: |
| Cases | 20.673 | 28.875 | 1.178 | 1.866 |
| Pending | 127.249 | 149.177 | 1.132 | 4.345 |

`EXPLAIN (ANALYZE, BUFFERS, TIMING OFF)` showed the case OFFSET scan visiting 95,001 index rows. The pending OFFSET control scanned the table and used a 16,680 kB external merge sort. Both first pages used the expected index. Each deep cursor query fetched one anchor row by primary key, then read 25 tied rows and one earlier row via the queue index. The test checks the first and deep plans for the expected index and the absence of sequential scans. Timings are observations, with no machine-specific pass threshold.

| Loopback HTTP GET with both lists | p50 ms | p95 ms | Last response bytes |
| --- | ---: | ---: | ---: |
| First page | 75.401 | 137.333 | 14,814 |
| Deep page | 76.364 | 125.273 | 14,814 |

Both HTTP checks required 200, 25 rows in each array and both next cursors on every request. These measurements include Basic authentication with BCrypt, the read transaction, serialization and transfer. They exclude browser rendering. First and deep HTTP batches ran consecutively. Their small sample sizes and uncontrolled host load limit comparisons between the batches. Concurrent client loads, cold caches, throughput, migration duration at scale and the cost of the additional trigger under sustained writes were not measured.
