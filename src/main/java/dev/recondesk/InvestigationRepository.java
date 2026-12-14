package dev.recondesk;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class InvestigationRepository {
    private final JdbcTemplate db;
    private final CaseSummaries summaries;

    InvestigationRepository(JdbcTemplate db, CaseSummaries summaries) {
        this.db = db;
        this.summaries = summaries;
    }

    CaseSummary requireVisible(UUID workspace, UUID id) {
        return summaries.findByWorkspaceAndId(workspace, id)
            .orElseThrow(() -> new ReviewRejected(ReviewRejected.Reason.MISSING));
    }

    int claimIfAvailable(Operator user, UUID id, int version) {
        return db.update("""
            UPDATE investigations SET state='CLAIMED', owner=?, version=version+1
            WHERE workspace=? AND id=? AND state='OPEN' AND version=?
            """, user.username(), user.workspace(), id, version);
    }

    int decideIfCurrent(Operator user, UUID id, int version, long revision, ReviewDecision decision) {
        // The import trigger locks this same row. PostgreSQL rechecks the predicate after waiting.
        return db.update("""
            UPDATE investigations SET state=?, version=version+1
            WHERE workspace=? AND id=? AND state='CLAIMED' AND owner=? AND version=? AND evidence_revision=?
            """, decision.target.name(), user.workspace(), id, user.username(), version, revision);
    }
}
