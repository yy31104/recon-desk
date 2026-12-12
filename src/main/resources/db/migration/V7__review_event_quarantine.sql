-- Never copy a rejected Kafka key, value, headers or exception text into PostgreSQL.
CREATE TABLE review_event_quarantine (
    topic text NOT NULL CHECK (topic = 'recon.review.v1'),
    partition_id integer NOT NULL CHECK (partition_id >= 0),
    record_offset bigint NOT NULL CHECK (record_offset >= 0),
    reason text NOT NULL CHECK (reason IN (
        'TOMBSTONE', 'INVALID_UTF8', 'INVALID_EVENT', 'KEY_MISMATCH', 'AUDIT_MISMATCH'
    )),
    quarantined_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    acknowledged_at timestamptz,
    PRIMARY KEY (topic, partition_id, record_offset)
);

CREATE INDEX review_event_quarantine_open ON review_event_quarantine (quarantined_at)
    WHERE acknowledged_at IS NULL;
