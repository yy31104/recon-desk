package dev.recondesk;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class AuditRepository {
    private final JdbcTemplate db;

    AuditRepository(JdbcTemplate db) {
        this.db = db;
    }

    int appendEvent(Operator user, CaseSummary item, UUID reportId, Integer ordinal, String reason) {
        // Omitting the ordinal is valid only when one observation matches.
        return db.update("""
            INSERT INTO case_events (case_id, version, state, actor, reason, report_id, ordinal, evidence_revision)
            SELECT case_id, ?, ?, ?, ?, report_id, min(ordinal),
                   (SELECT evidence_revision FROM investigations WHERE id=?)
            FROM observations WHERE workspace=? AND case_id=? AND report_id=?
              AND (CAST(? AS integer) IS NULL OR ordinal=?)
            GROUP BY case_id, report_id HAVING count(*)=1
            """, item.version(), item.state().name(), user.username(), reason, item.id(), user.workspace(),
            item.id(), reportId, ordinal, ordinal);
    }
}
