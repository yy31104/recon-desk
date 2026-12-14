package dev.recondesk;

import org.springframework.jdbc.core.JdbcTemplate;

final class ReviewProjection {
    private final JdbcTemplate db;

    ReviewProjection(JdbcTemplate db) {
        this.db = db;
    }

    boolean applyIfAudited(ReviewChange event, ReviewOffset offset) {
        // Distinguish stale deliveries from missing audit evidence. A previously rejected
        // offset stays rejected even if a matching review is committed after quarantine.
        return db.queryForObject("""
            WITH evidence AS (
                SELECT case_id, version, state FROM case_events WHERE case_id=? AND version=? AND state=?
            ), applied AS (
                INSERT INTO review_projection(case_id, version, state)
                SELECT * FROM evidence WHERE NOT EXISTS (
                    SELECT FROM review_event_quarantine WHERE topic=? AND partition_id=? AND record_offset=?)
                ON CONFLICT (case_id) DO UPDATE SET version=excluded.version, state=excluded.state,
                    projected_at=clock_timestamp()
                WHERE review_projection.version < excluded.version
            )
            SELECT EXISTS (SELECT FROM evidence)
            """, Boolean.class, event.caseId(), event.version(), event.state().name(),
            offset.topic(), offset.partition(), offset.position());
    }
}
