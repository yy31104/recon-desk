package dev.recondesk;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
class ReviewHistoryReader {
    private final JdbcTemplate db;
    private final InvestigationRepository cases;

    ReviewHistoryReader(JdbcTemplate db, InvestigationRepository cases) {
        this.db = db;
        this.cases = cases;
    }

    record Event(int version, InvestigationState state, String actor, String reason, UUID reportId,
                 Instant occurredAt, int ordinal, Long evidenceRevision) {}

    List<Event> findHistory(UUID workspace, UUID id) {
        cases.requireVisible(workspace, id);
        return db.query("""
            SELECT e.version, e.state, actor, reason, report_id, occurred_at, ordinal, e.evidence_revision
            FROM case_events e JOIN investigations i ON e.case_id=i.id
            WHERE i.workspace=? AND i.id=? ORDER BY e.version
            """, (rs, row) -> new Event(rs.getInt(1), InvestigationState.valueOf(rs.getString(2)), rs.getString(3),
                rs.getString(4), rs.getObject(5, UUID.class), rs.getTimestamp(6).toInstant(), rs.getInt(7),
                rs.getObject(8, Long.class)), workspace, id);
    }
}
