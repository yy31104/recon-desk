package dev.recondesk;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class ReportImporter {
    private final JdbcTemplate db;

    ReportImporter(JdbcTemplate db) {
        this.db = db;
    }

    record Receipt(UUID id, String digest, boolean replay, boolean reconciled,
                   int observations, int pending) {}

    @Transactional
    Receipt store(MatchReport report, byte[] raw) {
        String digest = sha256(raw);
        UUID id = UUID.randomUUID();
        int inserted = db.update("""
            INSERT INTO reports (id, workspace, provider, digest, payload, business_date,
                                 statement_version, matcher_revision, reconciled)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (workspace, provider, digest) DO NOTHING
            """, id, report.workspace(), report.provider(), digest, raw, report.businessDate(),
            report.statementVersion(), report.matcherRevision(), report.reconciled());

        if (inserted == 0) {
            // A fresh READ COMMITTED statement sees the winner after the unique-index wait.
            UUID existing = db.queryForObject("""
                SELECT id FROM reports WHERE workspace=? AND provider=? AND digest=?
                """, UUID.class, report.workspace(), report.provider(), digest);
            return new Receipt(existing, digest, true, report.reconciled(), 0, 0);
        }

        // Acquire case keys in the same order even if two reports list them differently.
        var issues = report.issues().stream().sorted(Comparator.comparing(MatchReport.Issue::scope)
            .thenComparing(MatchReport.Issue::category).thenComparing(MatchReport.Issue::objectId)
            .thenComparing(MatchReport.Issue::field)).toList();
        int ordinal = 0;
        for (var issue : issues) {
            UUID caseId = findOrCreate(report, issue);
            db.update("""
                INSERT INTO observations (workspace, provider, report_id, ordinal, case_id, expected, actual, refs)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb)
                """, report.workspace(), report.provider(), id, ordinal++, caseId,
                issue.expected().toString(), issue.actual().toString(), issue.refs().toString());
        }
        for (var key : report.pending()) {
            db.update("INSERT INTO pending_settlements (report_id, provider_key) VALUES (?, ?)", id, key);
        }
        return new Receipt(id, digest, false, report.reconciled(), issues.size(), report.pending().size());
    }

    private UUID findOrCreate(MatchReport report, MatchReport.Issue issue) {
        LocalDate day = "SETTLEMENT_WINDOW".equals(issue.scope()) ? report.businessDate() : null;
        Object[] key = {report.workspace(), report.provider(), issue.scope(), issue.category(),
                        issue.objectId(), issue.field(), day};
        db.update("""
            INSERT INTO investigations (workspace, provider, scope, category, object_id, field, window_date)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (workspace, provider, scope, category, object_id, field, window_date) DO NOTHING
            """, key);
        return db.queryForObject("""
            SELECT id FROM investigations
            WHERE workspace=? AND provider=? AND scope=? AND category=? AND object_id=?
              AND field=? AND window_date IS NOT DISTINCT FROM ?
            """, UUID.class, key);
    }

    private static String sha256(byte[] input) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
