# Running the test suite

Run the commands from the repository root with Docker available. Java tests, browser tests and the replay each use their own disposable database.

## Check the four sample reports

~~~sh
(cd fixtures/ledgerops && shasum -a 256 -c SHA256SUMS)
~~~

## Verify the transaction first

Use a JDK 21 installation, a local Docker Engine and the included Maven Wrapper. The first run downloads Maven, packages and container images. Start with the focused check or run the entire suite.

```sh
./mvnw -B -ntp -Dtest=OwnershipTest,EvidenceDecisionTest,ReviewContractTest,ReviewChangeTest test
./mvnw -B -ntp clean verify
```

| What can fail? | Test to inspect | Required observation |
| --- | --- | --- |
| Two concurrent claims | [simultaneousClaimsHaveOneCommittedWinner](../src/test/java/dev/recondesk/OwnershipTest.java#L99) | Each of 20 fresh cases gets one 200, one 409 and one matching actor. |
| An audit insert fails | [failedAuditInsertRollsBackClaimOrDecision](../src/test/java/dev/recondesk/OwnershipTest.java#L187) | The forced database constraint causes a 500. The case and history stay unchanged for both operations. A valid retry succeeds. |
| The evidence set changes during a decision | [decisionWaitingBehindAnImportRechecksTheCommittedEvidenceBeforeWriting](../src/test/java/dev/recondesk/EvidenceDecisionTest.java#L52) | The stale decision returns 409. Only the earlier claim and its outbox row remain. A reviewed submission at the new revision succeeds. |
| Delivery cannot be queued | [enqueueFailureRollsBackClaimAndAudit](../src/test/java/dev/recondesk/ReviewEventsTest.java#L45) | No audit or outbox row survives the failed claim. |

The [service test](../src/test/java/dev/recondesk/ReviewContractTest.java#L27) calls both transactional methods through the Spring bean without an HTTP request. A non-existent observation must undo each otherwise valid update. The [state tests](../src/test/java/dev/recondesk/ReviewContractTest.java#L47) check both terminal outcomes across storage, queue, detail and history. They also reject `OPEN` and `CLAIMED` as decision inputs. The [message tests](../src/test/java/dev/recondesk/ReviewChangeTest.java) check the existing three-field Kafka format.

Expected storage errors appear during fault injection. Use the final Maven test result and assertions. The full suite uses PostgreSQL and Kafka Testcontainers. It also checks import idempotence, evidence paging, workspace separation and rejected messages. The optional [queue](../src/test/java/dev/recondesk/QueueBenchmark.java) and [session](../src/test/java/dev/recondesk/SessionBenchmark.java) benchmarks require explicit selection with `-Dtest` and have no performance threshold.

## Run the browser checks

Use a POSIX shell, Node.js 24.15 or newer in the 24.x line, or Node.js 26.x, npm, local Docker and recent Docker Compose. The demo image builds with Node 24. Install Chromium's OS dependencies if your environment needs them. Run the workloads in sequence to limit contention between Docker builds and time-limited test requests.

```sh
(cd web && npm ci --no-fund --no-audit && npm run build && npx playwright install chromium)
node simulation/run.mjs --e2e
node simulation/run.mjs --replay
node simulation/verify.mjs
```

* The [browser suite](../web/e2e/review.spec.ts#L127) uses a disposable stack with generated accounts. It covers conflicting reviewers, read-only handover, stale evidence, paging, a disconnected read and a response lost after commit. `npm run e2e` inside `web` invokes the same disposable runner.
* The [scripted replay](../simulation/run.mjs) automates three browser contexts and reads committed rows through PostgreSQL. It creates two extra synthetic report revisions in memory. Those revisions test selection across interruptions. The four saved fixture files remain unchanged.
* The [verifier](../simulation/verify.mjs) recomputes 10 checks across 27 actions from the newest local replay. Expect the two review pairs to carry counts `[1, 1, 5, 5]`. Fresh results, audit extracts and screenshots appear under `runs/`. The verifier needs a completed replay. No saved result is bundled.

## Optional monitoring

```sh
RECON_PORT=18085 GRAFANA_PORT=13005 ./demo.sh full up
```

The optional stack adds a local Kafka broker, Prometheus and Grafana. Use the generated `.env.full` credentials for [the app](http://127.0.0.1:18085/) and the `operator` account with `GRAFANA_PASSWORD` for [Grafana](http://127.0.0.1:13005/d/recon-desk). See the [quarantine guide](quarantine.md). Stop with `RECON_PORT=18085 GRAFANA_PORT=13005 ./demo.sh full down`. Do not distribute generated environment files, volumes or test output.

## Recovery and rollback

The recovery drill backs up one PostgreSQL instance, rejects a corrupt copy, restores the backup on a second empty instance and checks that the application can read and write there.

~~~sh
python3 ops/recovery/run.py
~~~

For a rollback exercise, use a full Git checkout so the runner can verify the older application against its pinned input digests. It installs the new migrations on a disposable volume, records a decision and starts the older application on that volume again.

~~~sh
python3 ops/rehearsal/run.py --current
~~~

Run the Docker exercises one at a time. See [pagination results](pagination.md) for a separate, opt-in measurement.
