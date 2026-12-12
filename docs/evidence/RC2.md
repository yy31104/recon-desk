# Recon Desk 0.2.0-RC2

**12 December 2026 · Synthetic data · Local application and private CI**

The [74-file manifest](RC2.sha256) identifies the release inputs, including the CI workflow, Maven wrapper, database migrations, test fixtures, Angular source, lockfile, browser simulation, monitoring configuration and Compose overlays. Its SHA-256 is `f62f1cda2ef2cd1d5bcd71c0254ae889ec9812d704ebbb0a1529098b4e09d97c`. Credentials, generated output, evidence screenshots, release notes and local inspection scripts are outside that build identity.

```sh
shasum -a 256 -c docs/evidence/RC2.sha256
sh docs/evidence/verify-inputs.sh | cmp - docs/evidence/RC2.sha256
```

## Private GitHub Actions

[Run 48910086427](https://github.com/yy31104/recon-desk/actions/runs/48910086427) succeeded on Ubuntu at [31ab348](https://github.com/yy31104/recon-desk/commit/31ab3481a4aebc8cbd1d9d204ed64e82aab4e38f). The [selected hosted log lines](rc2/hosted.txt) show **48 Java tests with no skips**, **5 Chromium tests** and **27 replay actions with 10 passing checks**. Both stored review events point to the five-entry observation. All 74 release inputs match the tested commit. The readiness, upgrade, benchmark and live monitoring exercises below ran locally. CI used fresh Testcontainers and Compose environments. It did not publish an application image or deploy a service.

## What changed

A reviewer can pick an observation, leave the case and return to it. Claims and decisions use the same stored evidence identity displayed to the reviewer. Drafts are keyed by case ID, report ID and ordinal. A decision requires an explicit selection. The history includes the stored observation number. See the [API contract](../contract.md) for indexing and backward compatibility.

The [RC1 control](rc2/reference/result.json) and [RC2 run](rc2/candidate/result.json) executed the same 27 actions on separate fresh PostgreSQL databases using Chromium 153. The deliberately constructed interruption scenario gives the same investigation two rows in one statement and a newer statement. The target observation has five expected journal entries. The scenario demonstrates a reproducible failure mode. Its frequency in other inputs is unknown.

| Checkpoint | RC1 | RC2 |
| --- | ---: | ---: |
| Initially selected | 5 | 5 |
| After visiting another case | 8 | 5 |
| After claim | 3 | 5 |
| Committed claim and decision, SQL | 3 and 3 | 5 and 5 |
| Reload | 8 | 5 |
| Predefined checks passed | 4/10 | 10/10 |

The [control audit](rc2/reference/audit.json) and [candidate audit](rc2/candidate/audit.json) are read directly from the synthetic database. The [checks](../../simulation/score.mjs) compare identity, ordinal, expected value, decision reason, ownership, history and the pending settlement. This run repeats an AI-assisted scenario deterministically. It involved no new participant or live model. It measures neither satisfaction nor adoption.

## Local verification

| Exercise | Observation |
| --- | --- |
| [Java 21 verification and Chromium](rc2/checks.txt) | 48 Java tests passed with 0 skips, errors or failures. Five browser tests passed in 4.5 s |
| Concurrent requests | 20 independent races, each with one 200, one 409 and one committed claim. Identical imports returned 200 and 201 for one report |
| [Keyset paging](Queue.md) | 100,000 rows per measured queue plus 20,000 in another workspace. All deep rows and their order matched the OFFSET controls. Both lists returned 25 rows with separate cursors |
| [Kafka delivery](Events.md) | Broker outage, enqueue failure, lost publication mark and failed projection tested. Versions 1, 1, 2, 1 left one unchanged v2 projection |
| [Monitoring](Monitoring.md) | Six alert rules checked. Live scrape loss and outbox delay fired and cleared. All 11 Grafana panels rendered |
| Full local mode | Five services and separate credentials. Imports returned 201/201 then 200/200 on repeat startup. Active scrape, enabled workers, healthy sample and 11 dashboard panels confirmed |
| [Local rollback](../../ops/rehearsal/rc2-results.txt) | 45.90 s including cleanup. A broken V3 failed before routing. V4 indexed the old pending key and V5 queued the existing claim. B wrote the decision. Cold RC1 read the same owner, reason, report and ordered history on the same V5 volume |

The first integrated run caught a trigger using the writer's schema search path. The trigger now uses the migration schema. The original zero-port Compose binding was intermittent on Docker Desktop. The runner now reserves an available loopback port briefly, then checks Docker's binding before seeding. Both corrections passed the combined rerun. No case mutation was mocked.

## Reproduce

Use the [README prerequisites](../../README.md#verify). The first two commands below read saved evidence without a running service. The remaining commands create disposable infrastructure or start the indicated demo. The full readiness check expects an untouched initial seed. Wait for Prometheus to scrape before invoking it.

```sh
node simulation/verify.mjs docs/evidence/rc2/candidate
shasum -a 256 -c docs/evidence/RC2.sha256
./mvnw -B -ntp clean verify
./mvnw -B -Dtest=QueueTest,QueueBenchmark,ImportTest test
node simulation/run.mjs --e2e
node simulation/run.mjs --replay
node simulation/verify.mjs
python3 -u ops/rehearsal/run.py --rc2
./demo.sh full up
python3 ops/local_readiness.py --full
```

For the original failure, extract the baseline from a full clone into a new temporary directory. The control checks the [original manifest](RC1.sha256) before building and intentionally exits 1 on the six mismatches. Exit 2 indicates a runner fault. The new rehearsal script accepts the baseline from Git history or the original ZIP under release/. It verifies each original input before use.

```sh
baseline=$(mktemp -d)
git archive 36b000923faa8842f766d045c0cec8669e2090ed | tar -x -C "$baseline"
node simulation/run.mjs --reference "$baseline"
```

For a new facilitated AI exercise, run `node simulation/run.mjs --live`. Give each participant agent only its own [role](../../simulation/roles/) and current view. Use synthetic text only. Keep the resulting traces local under the ignored runs/ directory. The runner does not call an AI service.

## Operational boundaries

* The rollback exercise is a readback check with one unique observation. RC1 cannot represent the new ordinal on multi-observation writes. Suspend such writes if falling back to RC1. The exercise preserved V1–V5 and required new logins. No data restore or zero-downtime switch was measured.
* Kafka is optional and single-node. Application sessions are in memory. The queue benchmark has one client on a shared host. No load or availability guarantee follows.
* [J1](J1.md), [J2](J2.md), [J3](J3.md), [C1](C1.md) and [C2](C2.md) describe RC1. Their counts, commands and build identifiers are historical. Hosted application deployment remains deferred. No Cloud Run, Cloud SQL, IAM, managed rollback, hosted logs, spend or teardown was exercised.
* The [cloud plan](../operations/cloud-runbook.md) predates the new migrations. Its prices and grants cannot be reused without review. Account for new tables, trigger permissions, schema locking and backfill time. Background publishing needs its own execution and connectivity plan. The optional broker, monitoring services and their storage have no cloud allocation.
