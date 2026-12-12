# Concurrent queue reads during imports

On 2026-12-12, eight independent viewer sessions completed **800 HTTP queue reads** while a ninth session imported 25 synthetic reports. Every import overlapped at least one read. All 800 reads returned 200, all 25 imports returned 201, and every page matched an allowed database ordering. The test recorded zero HTTP errors and zero page mismatches.

## Reproduce

Run the [opt-in benchmark](../../src/test/java/dev/recondesk/SessionBenchmark.java) from the project root with Java 21 and Docker. It starts its own Spring server on a random loopback port and PostgreSQL in Testcontainers. It uses no existing demo credentials or volumes. The class name keeps it outside the default test suite.

```sh
./mvnw -B -ntp -Dtest=SessionBenchmark test
```

## Observed latency

The [sanitized local run](../../ops/queue/sessions.txt) used PostgreSQL 18.6. The 36.298 s Maven duration includes setup, data generation, authentication, warmup, verification and teardown.

| HTTP operation | Samples | p50 | p95 | p99 |
| --- | ---: | ---: | ---: | ---: |
| First queue page | 400 | 16.715 ms | 37.948 ms | 48.788 ms |
| Deep cursor page | 400 | 22.421 ms | 53.330 ms | 61.904 ms |
| Report import | 25 | 34.196 ms | 58.975 ms | 189.937 ms |

Elapsed time covers Java HTTP client send through receipt of the full response body. Request construction, JSON validation and waiting between rounds are excluded. Percentiles use the nearest rank, taking the ceiling of the sample count multiplied by the requested fraction. With only 25 imports the reported p99 is the slowest import.

## Workload and correctness checks

* [The fixture](../../ops/queue/fixture.sql) starts each queue with 100,000 rows in the test workspace and 20,000 in an isolated workspace. Groups of 5,000 share timestamps. Each response contains 25 cases and 25 pending settlement keys.
* Eight clients sign in as the same viewer and one as reviewer-alex. Each has a separate cookie store and CSRF form login. The test verifies nine distinct session IDs and warms each reader with one first and one deep request.
* A barrier starts 25 rounds. In each, every reader issues two first/deep pairs while the writer submits one report. The writer alternates synthetic variants of provider_ahead and unassigned with distinct object IDs, adding 13 cases and 12 pending keys.
* A first page must match the complete SQL order either before or after that round's single import. Both lists must reflect the same snapshot. A session cannot go backwards within the round.
* Each reader starts after 94,975 seeded rows and follows returned cursors across 50 consecutive deep pages. The test compares all 1,250 case IDs and 1,250 report/key pairs per reader against the pre-import SQL order, including a timestamp boundary. Any gap, duplicate or wrong order fails the comparison.

This single local run measures a synchronized, closed-loop workload on warm reader connections. It does not measure internet latency, distinct human users, browser rendering, sustained arrival rates or production capacity. Timing overlap at the client does not establish simultaneous execution inside PostgreSQL.
