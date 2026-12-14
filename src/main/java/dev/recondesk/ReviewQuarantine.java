package dev.recondesk;

import org.springframework.jdbc.core.JdbcTemplate;

// Only the delivery coordinates cross the storage boundary.
record ReviewOffset(String topic, int partition, long position) {}

final class ReviewQuarantine {
    enum Reason { TOMBSTONE, INVALID_UTF8, INVALID_EVENT, KEY_MISMATCH, AUDIT_MISMATCH }

    private final JdbcTemplate db;

    ReviewQuarantine(JdbcTemplate db) {
        this.db = db;
    }

    void reject(ReviewOffset offset, Reason reason) {
        db.update("""
            INSERT INTO review_event_quarantine(topic, partition_id, record_offset, reason)
            VALUES (?, ?, ?, ?) ON CONFLICT (topic, partition_id, record_offset) DO NOTHING
            """, offset.topic(), offset.partition(), offset.position(), reason.name());
    }
}
