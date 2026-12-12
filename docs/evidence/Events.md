# Optional review events

The HTTP response depends on a PostgreSQL commit. [Flyway V5](../../src/main/resources/db/migration/V5__review_outbox.sql) adds an outbox row with the audit event in that transaction and backfills existing audit rows. A failed enqueue rolls back the review change. The default application keeps accumulating rows with no Kafka workers or broker dependency at startup.

## Run a disposable demo

Start from a fresh directory. The regular demo creates the credentials, database and two synthetic reports. The [overlay](../../compose.events.yaml) enables the workers with `RECON_EVENTS_ENABLED=true` and `RECON_KAFKA_BOOTSTRAP_SERVERS=kafka:9092`. Kafka has no published host port.

```sh
./demo.sh up
docker compose -f compose.yaml -f compose.events.yaml up --no-build --wait --wait-timeout 90
docker compose -f compose.yaml -f compose.events.yaml stop kafka
```

Sign in as reviewer-alex. Claim the open case and record an escalation. Wait for a retry, then check the first query. Restart just the broker and repeat the query. The two rows should have publication timestamps and the projection should be at version 2.

```sh
docker compose exec -T db psql -U recon -d recon -c \
  'SELECT version, attempts, published_at FROM review_outbox ORDER BY version'
docker compose -f compose.yaml -f compose.events.yaml up --no-deps --no-build --wait kafka
docker compose exec -T db psql -U recon -d recon -c \
  'SELECT version, attempts, published_at FROM review_outbox ORDER BY version' \
  -c 'SELECT version, state FROM review_projection'
```

Use both Compose files for teardown. Omit `--volumes` and keep the credentials to resume later. The following commands **delete this demo's PostgreSQL and Kafka data and generated credentials**.

```sh
docker compose -f compose.yaml -f compose.events.yaml down --volumes
./demo.sh reset --yes
```

## Delivery contract

[ReviewEvents](../../src/main/java/dev/recondesk/ReviewEvents.java) publishes to `recon.review.v1` with the case UUID as key. The JSON fields are `caseId`, `version` and `state`. The pair (caseId, version) is the stable event identity. Reasons, usernames and report payloads stay in PostgreSQL.

* Each worker locks one due row with `FOR UPDATE SKIP LOCKED`. A lower unpublished version blocks its successors, even during backoff. The worker holds one database connection across a bounded send. This favors a simple ordering rule over throughput.
* The publisher marks delivery after a Kafka acknowledgement. A failed attempt reschedules the row with 1–64 second exponential backoff. A crash between acknowledgement and commit can produce duplicates.
* Consumer group `recon.review-projection.v1` updates a local read model against the immutable audit rows. Only a higher version advances the projection. Offsets commit after successful writes. A failed batch restarts from the last committed offset.

## Local results on 2026-12-12

`./mvnw -B -Dtest=ReviewEventsTest test` passed **2/2** on Java 21, PostgreSQL 18.6 and Apache Kafka 4.4.0 using Testcontainers. [The integration tests](../../src/test/java/dev/recondesk/ReviewEventsTest.java) forced each failure below.

| Exercise | Observation |
| --- | --- |
| Enqueue constraint failure | HTTP 500, OPEN case, zero audit and outbox rows |
| Unreachable broker, then a locked first version | Both rows pending. A second connection could not publish version 2 first |
| Broker acknowledged version 1, database rejected the delivery mark | Real Kafka records started with versions 1, 1, 2 |
| First version 2 projection rejected, then stale version 1 replayed | Consumer restarted. Observed versions 1, 1, 2, 1 and committed offset 4. One unchanged ESCALATED v2 projection including its timestamp, two audit rows |
| Separate Compose stop/start with an unchanged app container | Claim and decision both returned 200 while Kafka was stopped. Two pending rows, only version 1 attempted. Both published and ESCALATED v2 projected after broker return |

This demonstrates at-least-once delivery with an idempotent local projection. The single plaintext broker relies on local topic creation and shares the application's trust boundary. RC3 adds [durable quarantine](Quarantine.md) for rejected records. The outbox still has no pruning policy. The [RC2 hosted run](RC2.md#private-github-actions) repeated both Java integration tests. Broker disk loss, a multi-node cluster and external consumers were not tested.
