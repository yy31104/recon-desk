# Rejected review events

An entry in `review_event_quarantine` identifies a rejected Kafka record by topic, partition and offset. The [quarantine writer](../src/main/java/dev/recondesk/ReviewQuarantine.java) stores a bounded reason and the database timestamps the rejection. The raw record stays out of the table. The [consumer](../src/main/java/dev/recondesk/ReviewEventConsumer.java) commits offsets after processing the batch. A failed database write causes the consumer to restart from its last committed position.

When **ReconReviewQuarantined** fires, first check that the database sample is current. In the full local demo, inspect open rows in the intended database with this read-only query.

```sql
SELECT topic, partition_id, record_offset, reason, quarantined_at
FROM review_event_quarantine
WHERE acknowledged_at IS NULL
ORDER BY quarantined_at
LIMIT 25
```

Inspect the producer and event format for malformed records. For an audit mismatch, compare the authoritative case history and delivery state. Acknowledging a reviewed row preserves its coordinates and reason. The alert clears on a healthy sample after the last open record is acknowledged. Acknowledgement does not repair or replay an event.

The [integration test](../src/test/java/dev/recondesk/ReviewQuarantineTest.java) exercises database failure, offset replay, acknowledgement and a later valid decision. [Prometheus rules](../ops/monitoring/prometheus/alerts.yml) and [synthetic rule tests](../ops/monitoring/prometheus/rules.test.yml) cover the corresponding metric. The single local broker is disposable. Recreating a topic can reuse offsets.
