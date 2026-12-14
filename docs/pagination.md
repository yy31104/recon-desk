# Reading the next page of a long queue

A reviewer may scroll through thousands of cases with the same timestamp. A timestamp alone cannot tell the API where to resume. Recon Desk orders cases by creation time and case ID. The pending queue uses import time, report ID and provider key.

The [queue reader](../src/main/java/dev/recondesk/QueueReader.java) finds the anchor within the current workspace, fetches the remaining rows with that timestamp and then reads the next timestamp range. It asks for one extra row to decide whether to return another cursor.

## Local measurements

14 December 2026 · PostgreSQL 18.6 · Java 21 · Single client

The [fixture](../ops/queue/fixture.sql) puts 100,000 entries per queue in the measured workspace and 20,000 in another. Both methods return 25 entries and one lookahead row after row 94,975. The case query crosses a timestamp boundary. The benchmark checks that the two paths return identical ordered rows on every iteration.

| Queue | OFFSET median | Cursor median | OFFSET p95 | Cursor p95 |
| --- | ---: | ---: | ---: | ---: |
| Payment discrepancies | 16.959 ms | 1.131 ms | 20.645 ms | 1.930 ms |
| Pending settlements | 119.450 ms | 1.403 ms | 137.186 ms | 2.186 ms |

The [benchmark](../src/test/java/dev/recondesk/QueueBenchmark.java) alternated the two methods, discarded five warm-ups per method and timed 31 samples per method. JDBC timings include the row mapping and, for cursor reads, the anchor lookup. They measure one client over synthetic data.

The [PostgreSQL plans](../ops/queue/plans.txt) show why the difference grows with depth. For cases, OFFSET visited 95,001 index rows. The two indexed cursor ranges supplied 25 rows and one row respectively, in addition to the anchor lookup. For pending settlements, the dedicated lookup table adds storage and extra writes on import.

## What the UI waits for

The HTTP endpoint reads both queues and serializes the response. In the same local run, the median request time was 62.30 ms on the first page and 62.40 ms on the deep page. Those values include both lists. A speedup for a single SQL query does not imply the same improvement for a browser request.

## Reproduce

Run from the root with Java 21 and Docker available.

```sh
./mvnw -B -ntp -Dtest=QueueBenchmark test
```

See the [case index](../src/main/resources/db/migration/V3__workspace_queue.sql) and [pending queue migration](../src/main/resources/db/migration/V4__pending_queue.sql). The test seeds its own database. Exact timings depend on the machine and other local workloads.
