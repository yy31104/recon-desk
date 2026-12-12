# Case evidence and review consistency

## Reading a case

`GET /cases/{id}` returns `investigation`, `observations` and `evidenceRevision`. It defaults to 25 rows and accepts `limit` from 1 through 100. Pass `nextCursor` as `cursor` to continue. The final page omits `nextCursor`. Reports sort by import time descending, then report UUID and observation ordinal ascending. Each response uses one read-only REPEATABLE READ transaction. A later request sees a fresh snapshot. Return to the first page to see newly imported rows ahead of the anchor.

Use both `focusReportId` and `focusOrdinal` to retrieve a previously selected observation. A selection outside the page appears once under `focused` and leaves the page size and cursor unchanged. An on-page selection appears only in `observations`. The server resolves cursor timestamps at PostgreSQL precision. A missing or foreign case returns 404. Bad cursors, invalid limits, incomplete focus pairs and anchors outside the visible case return 400.

`ordinal` is the permanent audit key within a report. The importer sorts issues by case key for consistent lock order. New imports also retain the original zero-based `sourceIndex` into `issues[]`. The provenance panel shows the exact JSON lookup, for example `issues[29]`. Legacy rows have a null source index and can still be identified by report and ordinal.

## Write and upgrade behavior

[V6](../../src/main/resources/db/migration/V6__case_evidence.sql) backfills the ordering keys and counts committed observations per investigation. It leaves existing evidence and event identities intact. The migration takes table locks while it copies the keys and builds the index. Allow for this write pause and extra disk space on large upgrades.

An AFTER INSERT statement trigger projects each inserted observation and increments the affected investigation's `evidence_revision` by the number inserted. This also covers writers that omit `source_index`. [ReportImporter](../../src/main/java/dev/recondesk/ReportImporter.java) resolves each case once per report and inserts up to 128 observations per statement. A 257-row import produced three counter updates to 128, 256 and 257. A forced constraint violation in the second batch of a later report rolled back the entire import, including its first batch and counter changes. Replaying identical bytes leaves the count unchanged.

Claims and decisions advance the independent review `version`. A decision should send both `version` and the displayed `evidenceRevision`. The trigger and decision update lock the same investigation. A waiting decision rechecks the count after an import commits and returns 409 on a stale count. An omitted revision is treated as 1 for compatibility. A later import leaves an existing decision and its recorded revision intact. [V8](../../src/main/resources/db/migration/V8__review_evidence_snapshot.sql) leaves historical event revisions unknown.

## Reproduce locally

Run from the repository root with Java 21 and Docker. The tests use disposable PostgreSQL 18 containers and generated credentials.

```sh
./mvnw -B -Dtest=EvidenceTest,EvidenceDecisionTest,ImportTest test
```

[EvidenceTest](../../src/test/java/dev/recondesk/EvidenceTest.java) exercises V5 to V6 to V8, old writer compatibility, concurrent imports, rollback, scoped anchors and a full-sort oracle. [EvidenceDecisionTest](../../src/test/java/dev/recondesk/EvidenceDecisionTest.java) observes a blocked decision before committing the import. The three suites passed 14 tests together locally.

The large fixture has one investigation, 2,000 reports and 50,000 observations in four groups of 12,500 identical timestamps. [EvidenceReader](../../src/main/java/dev/recondesk/EvidenceReader.java) seeks within a timestamp and below it separately. The test compares the next 25 HTTP results after row 37,490 against the full sort. It prints `EXPLAIN (ANALYZE, BUFFERS, TIMING OFF)` for the actual page SQL and rejects sequential scans of the three data tables.

| Page | Ordering index rows | Observation lookups | Report lookups | Shared buffer hits | SQL execution |
| --- | ---: | ---: | ---: | ---: | ---: |
| First | 26 | 26 | 26 | 211 | 0.143 ms |
| After row 37,490 | 10 tied + 16 older | 26 | 26 | 215 | 0.233 ms |

These are individual warm-cache local samples, including one lookahead row. They exclude authentication, cursor resolution, optional focus, serialization and transport. An earlier join scanned all 2,000 report headers. Bounded lateral lookups used the unique observation index and report primary key on both pages. Timings depend on the machine and other local activity.
