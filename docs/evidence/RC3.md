# Recon Desk 0.3.0-RC3

12 December 2026 · Synthetic data · Local application and private GitHub Actions

[One-page project summary](../Recon-Desk.pdf) · [Interactive offline comparison](../Recon-Desk.html) · [API contract](../contract.md) · [Earlier RC2 evidence](RC2.md)

## Verified release

[Run 48913560747](https://github.com/yy31104/recon-desk/actions/runs/48913560747) succeeded on the standard Ubuntu runner at [a40f583](https://github.com/yy31104/recon-desk/commit/a40f5831d94fcb7d5b5e53648697253ecd6ed88f). The [selected hosted log](rc3/hosted.txt) and [local output](rc3/checks.txt) show **57 Java tests without skips**, **7 Chromium scenarios** and **10 checks across a 27-action replay**. The hosted job also checked the release manifest, tested seven Prometheus rules and restored a fresh PostgreSQL instance. The later documentation commit contains the receipts, case study and optional local Grafana drill.

[89 inputs](RC3.sha256) cover the workflow, build files, application, migrations, tests, fixtures, simulation, Compose, monitoring configuration, recovery and upgrade scripts. Manifest SHA-256 is `2f71f49e8c8014aa1069e6315e27507e296e6b8f5ee36e29be631efe4c971f17`. Reports, screenshots, local readiness checks and the optional live alert script sit outside this list.

Run from the root of the source archive or its corresponding checkout. These commands do not start a service.

```sh
shasum -a 256 -c docs/evidence/RC3.sha256
sh docs/evidence/verify-inputs.sh | cmp - docs/evidence/RC3.sha256
node simulation/verify.mjs docs/evidence/rc3/candidate
```

## From chosen evidence to committed decision

The [earlier control](rc2/reference/result.json) and [current run](rc3/candidate/result.json) have identical step arrays and the same target report digest. The reviewer selected the second row in statement 1. Its expected count was five. The PostgreSQL extracts show that the [original](rc2/reference/audit.json) stored three and the [current build](rc3/candidate/audit.json) stored five for **both** actions. RC2 fixed that original bug. RC3 keeps the fix across page boundaries and concurrent imports. These are deterministic synthetic scenarios. No new human study took place.

| Failure exercise | Observed result |
| --- | --- |
| Two claims for one open case, repeated 20 times | Each race committed one owner and one event. The other claim returned 409. |
| [Import holds the database lock](../../src/test/java/dev/recondesk/EvidenceDecisionTest.java) | A blocked decision saw the new revision after the import committed. No stale event or outbox row was written. |
| [Mobile reviewer pins row 30](../../web/e2e/review.spec.ts) | A new report invalidated the choice. The note survived. The reviewer inspected new evidence, returned to the pinned row and explicitly decided at revision 31. A subsequent report left the decision intact. |
| Browser loses the 200 response after commit | A read reconciled the exact event. One POST, one claim and one decision. |
| Storage rejects an audit insert | The state change rolled back. The API returned a reference UUID matching a bounded failure log entry. |

[Source position and paging](Evidence.md) are separate from audit identity. V6 records the original issue position on new imports and indexes evidence by case. V8 captures the available observation count with each new event. Legacy positions and event counts remain unknown. Evidence pages are individually consistent. Reading a page cannot prove that a person inspected every row.

## Performance, delivery and recovery

* [Concurrent HTTP workload](Concurrency.md) · Eight independent cookie sessions shared one viewer identity. A ninth session submitted 25 reports. All 800 queue reads matched an allowed order. First and deep p95 were 37.948 and 53.330 ms in this single local run. The separate [50,000-observation plan](Evidence.md) fetched 26 keys for a 25-row page.
* [Delivery and quarantine](Quarantine.md) · The consumer stored 12 distinct rejections and did not duplicate them on replay. The [live alert drill](AlertDrill.md) checked all 16 Grafana queries and proved that a following valid claim reached the projection.
* [Application rollback](../../ops/rehearsal/rc3-results.txt) · A deliberately broken V3 was rejected. RC1 remained available. RC3 inherited an earlier claim, completed the review and preserved both outbox rows. A cold RC1 restart read the same common fields on the retained V1–V8 schema. This covers one unambiguous observation and application rollback only. Older binaries lack the new revision check. Pause writes before a real downgrade. V6 also needs time and space to backfill its ordering table.
* [Database restore](Recovery.md) · The local run and CI each used a second PostgreSQL cluster. Both rejected a damaged archive, compared 11 tables and verified the restored application could write. The local target took 12.57 seconds through readback and CI took 14.71 seconds. A later source-only report demonstrated the snapshot boundary. Neither exercise recovered Kafka logs or measured a production recovery objective.

```sh
./mvnw -B -ntp -Dtest=SessionBenchmark test
python3 -u ops/rehearsal/run.py --rc3
python3 -u ops/recovery/run.py
python3 -u ops/monitoring/quarantine.py
```

The upgrade drill uses RC1 from full Git history or the bundled earlier release. The preserved `--rc2` mode selects the frozen RC2 archive or commit. Start with a local Docker Engine and use the [README](../../README.md) for tool requirements and isolated demo instructions. No cloud environment or public deployment is part of this release.
