# RC3 review event quarantine

[The consumer](../../src/main/java/dev/recondesk/ReviewEvents.java) reads bytes from `recon.review.v1` so decoding failures can be handled at a known Kafka offset. It requires a canonical UUID matching the key, an integer version and a review state backed by immutable case history. Invalid records get one durable [V7](../../src/main/resources/db/migration/V7__review_event_quarantine.sql) entry per topic, partition and offset. Only a fixed reason, those coordinates and timestamps are stored. No rejected key, payload, headers or error text are copied.

The consumer commits offsets after the entire batch has been projected or quarantined. A database failure propagates and restarts consumption from the committed offset. Replay leaves existing quarantine entries and acknowledgements unchanged. Even if a matching audit row appears later, the rejected offset cannot advance the projection. A new valid delivery can still advance it. Older valid deliveries leave the newer projection intact.

## Respond to ReconReviewQuarantined

The [binary gauge](../../src/main/java/dev/recondesk/ReviewMetrics.java) `recon_consumer_quarantine_open` uses an indexed existence check. It has no record labels. The [alert](../../ops/monitoring/prometheus/alerts.yml) fires on a healthy sample whenever any quarantine entry awaits review, including when workers are off. If sampling fails, investigate `ReconSampleFailed` first.

1. In the directory for the affected disposable full demo, inspect only open coordinates and reason codes. Keep raw Kafka data out of logs and evidence.

   ```sh
   full_db() {
     (unset COMPOSE_PROJECT_NAME
      docker compose --env-file .env.full -f compose.yaml -f compose.events.yaml -f compose.monitoring.yaml \
        exec -T db psql -X -v ON_ERROR_STOP=1 -U recon -d recon "$@")
   }
   full_db -c 'SELECT topic, partition_id, record_offset, reason, quarantined_at
               FROM review_event_quarantine WHERE acknowledged_at IS NULL
               ORDER BY quarantined_at LIMIT 25'
   ```

2. For `TOMBSTONE`, `INVALID_UTF8`, `INVALID_EVENT` or `KEY_MISMATCH`, verify the producing code and serialization. For `AUDIT_MISMATCH`, check that the producer and consumer use the intended demo database and topic. Compare the review history, outbox and projection. If a valid transition is missing, correct the producer and send a fresh delivery from verified audit evidence. Never fabricate a review or replay the rejected bytes.
3. After investigation, acknowledge only the selected entry. Set `PARTITION` and `OFFSET` to the inspected numbers in the same shell.

   ```sh
   full_db -v p="${PARTITION:?}" -v o="${OFFSET:?}" <<'SQL'
   UPDATE review_event_quarantine SET acknowledged_at=clock_timestamp()
    WHERE topic='recon.review.v1' AND partition_id=:'p' AND record_offset=:'o'
      AND acknowledged_at IS NULL
   RETURNING topic, partition_id, record_offset;
   SQL
   ```

4. Confirm the selected row was returned. Recheck open rows. The next healthy sample clears the alert after the last open entry is acknowledged. Acknowledgement preserves the rejection. Reset the database and broker together when retiring a demo because a recreated topic can reuse offsets.

## Local verification on 2026-12-12

```sh
./mvnw -B -ntp -Dtest=ReviewQuarantineTest,ReviewEventsTest,MonitoringTest test
docker run --rm --network none --entrypoint /bin/promtool --workdir /etc/prometheus \
  --volume "$PWD/ops/monitoring/prometheus:/etc/prometheus:ro" prom/prometheus:v3.13.7 check config prometheus.yml
docker run --rm --network none --entrypoint /bin/promtool --workdir /etc/prometheus \
  --volume "$PWD/ops/monitoring/prometheus:/etc/prometheus:ro" prom/prometheus:v3.13.7 test rules rules.test.yml
```

* Java 21, PostgreSQL 18.6, migrations V1–V8 and Kafka 4.4.0 passed **5/5** tests in 46.170 s including Maven startup. The [Kafka test](../../src/test/java/dev/recondesk/ReviewQuarantineTest.java) forced a failed quarantine write, verified 12 distinct rejections and a valid claim at committed offset 13, then rewound to zero. Acknowledged rows and the v1 timestamp were identical after replay. A new decision advanced to ESCALATED v2 at committed offset 14.
* The earlier delivery test still passed after a forced projection failure, with versions 1, 1, 2, 1 and one unchanged final projection. The scrape test observed 0 → 1 → 0 across two rejected records and acknowledgement.
* Promtool validated seven rules. Synthetic evaluations passed for firing, stale-sample suppression and acknowledgement. These runs did not test external notifications, multi-broker failover or retention. Quarantine rows accumulate until the disposable demo is removed.
