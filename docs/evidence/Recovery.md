# PostgreSQL recovery rehearsal

Run `python3 -u ops/recovery/run.py` from the checkout with Python 3, a local Docker Engine on a Unix socket and Docker Compose with `up --wait`. Allow time to build the [application image](../../Dockerfile) and obtain the PostgreSQL 18 and Kafka images. The script provides its own PostgreSQL, Kafka and demo credentials. It can run independently of the standard demo.

The [script](../../ops/recovery/run.py) uses the [existing form login, Compose and cleanup helpers](../../ops/rehearsal/run.py). It accepts no database address or backup path. It checks two randomly named projects for existing resources, generates separate demo passwords and uses a private temporary directory. Neither database publishes a port. Spring Boot receives distinct loopback ports. Both applications use the same newly built image.

## What the drill proves

1. **Seed the source.** Import the exact [provider-ahead](../../fixtures/ledgerops/provider_ahead.json) and [unassigned](../../fixtures/ledgerops/unassigned.json) fixtures. Reviewer Alex claims the case. The publisher sends the claim to Kafka and the consumer projects version 1. A separate incomplete synthetic record produces one open quarantine entry. Restart the source app with event workers disabled, then escalate using the evidence revision returned by the case. Version 2 stays in the outbox.
2. **Capture a recovery point.** Compare both report bodies and their hashes with the [fixture manifest](../../fixtures/ledgerops/SHA256SUMS). Read the complete queue, evidence, audit and role checks. Capture all rows of every public table, including Flyway history. Create a custom archive with [PostgreSQL 18 pg_dump](https://www.postgresql.org/docs/18/app-pgdump.html). After the dump completes, commit one additional report to the source.
3. **Reject a bad copy.** Start another empty PostgreSQL 18 instance. Require distinct container IDs, named volumes and PostgreSQL cluster identifiers. Remove the last 1,024 bytes from a copy of the archive. Check rejection by SHA-256, then independently submit those damaged bytes to [pg_restore](https://www.postgresql.org/docs/18/app-pgrestore.html) in a single transaction. Require a restore error and zero public tables afterward.
4. **Recover and compare.** Verify the intact archive's SHA-256 and restore only to the empty target with `--single-transaction --exit-on-error --no-owner --no-acl`. Compare all public rows before and after starting Spring Boot there. Keep target Kafka workers disabled throughout. Require identical API results for both original reports, the pending key, reviewer, escalation, observation position, evidence revision and ordered audit timestamps. A fresh viewer can read but gets 403 on a write. Another workspace sees an empty queue and gets 404 for the case, history and both reports.
5. **Prove independent writes.** The source-only post-dump report returns 404 on the target. Import a different report on the restored target and claim its new case. Check that the restored triggers create evidence, audit and pending delivery rows. The new report returns 404 on the source. Check the original source container, volume, rows and authenticated reads again.

## Recorded run

[Raw run output](../../ops/recovery/results.txt) records both cluster IDs, the image ID, logical row fingerprint, archive hash and teardown checks. The disposable fixture set is small. Timings use a monotonic clock on this machine.

On 2026-12-12, PostgreSQL 18.6 restored a **34,269-byte** archive. All **11 public tables** matched, including V1–V8 Flyway history, the version 1 projection, the unpublished version 2 decision and one unacknowledged `INVALID_EVENT` quarantine entry. The source and restored applications accepted independent writes.

| Phase | Observed time |
| --- | ---: |
| Create and save the custom archive | 0.18 s |
| Provision and verify a new empty PostgreSQL instance | 3.45 s |
| Reject the damaged copy twice and verify no partial tables | 0.25 s |
| Verify checksum, recheck emptiness and restore | 0.25 s |
| Compare stored rows, start Spring Boot and verify restored data | 8.62 s |
| **Target provisioning through verified readback** | **12.57 s** |
| **Entire drill including build, Kafka, write checks and cleanup** | **44.16 s** |

## Limits

* **Recovery point.** The logical backup contains the database snapshot selected by `pg_dump`. One later source commit was deliberately absent from the target. There is no continuous WAL archive, backup schedule or recovery point guarantee.
* **Recovery time.** The target interval includes provisioning, both rejection tests, restore, application startup and authenticated comparisons. It excludes detection, infrastructure procurement, image build, retrieving remote backups, traffic cutover and broker recovery. A production recovery time objective remains untested.
* **Scope.** This compares table rows, migration records and selected behavior. It does not certify every schema object. The in-memory comparisons suit a small synthetic dataset. The restore uses a new local database role and excludes ownership and grants. SHA-256 detects changes against this run's digest and does not establish archive provenance.
* **Messaging.** PostgreSQL preserves delivery timestamps, retries, projections and quarantine coordinates. Kafka topics and committed offsets live elsewhere. Before resuming workers after a real restore, reconcile the broker and downstream consumers against the audit log. The published claim might be absent from a replacement broker, and the pending decision might already have reached a consumer.
* **Cleanup.** The script tears down only its two projects, volumes and temporary image tag on success or a handled failure. It removes the temporary archive and credentials. Cached base images and build layers may remain. A hard kill or unavailable Docker daemon can interrupt cleanup. The log prints the generated project names for that reason.
