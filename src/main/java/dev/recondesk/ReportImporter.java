package dev.recondesk;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class ReportImporter {
    private static final int BATCH_SIZE = 128;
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

        // Preserve the original JSON position independently of lock order and audit identity.
        var issues = report.issues();
        var byCase = Comparator.comparing(MatchReport.Issue::scope)
            .thenComparing(MatchReport.Issue::category).thenComparing(MatchReport.Issue::objectId)
            .thenComparing(MatchReport.Issue::field);
        var positions = IntStream.range(0, issues.size()).boxed()
            .sorted(Comparator.comparing(issues::get, byCase)).toList();
        for (int start = 0; start < positions.size();) {
            var issue = issues.get(positions.get(start));
            int end = start + 1;
            while (end < positions.size() && byCase.compare(issue, issues.get(positions.get(end))) == 0) end++;
            UUID caseId = findOrCreate(report, issue);
            for (int i = start; i < end; i += BATCH_SIZE) {
                insertBatch(report, id, caseId, positions, i, Math.min(i + BATCH_SIZE, end));
            }
            start = end;
        }
        for (var key : report.pending()) {
            db.update("INSERT INTO pending_settlements (report_id, provider_key) VALUES (?, ?)", id, key);
        }
        return new Receipt(id, digest, false, report.reconciled(), issues.size(), report.pending().size());
    }

    // One statement per batch lets the database advance the counter once for all inserted rows.
    private void insertBatch(MatchReport report, UUID id, UUID caseId, List<Integer> positions, int start, int end) {
        String row = "(?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb)";
        var args = new ArrayList<Object>((end - start) * 9);
        for (int ordinal = start; ordinal < end; ordinal++) {
            int sourceIndex = positions.get(ordinal);
            var issue = report.issues().get(sourceIndex);
            Collections.addAll(args, report.workspace(), report.provider(), id, ordinal, caseId, sourceIndex,
                issue.expected().toString(), issue.actual().toString(), issue.refs().toString());
        }
        db.update("""
            INSERT INTO observations (workspace, provider, report_id, ordinal, case_id, source_index,
                                      expected, actual, refs)
            VALUES
            """ + String.join(", ", Collections.nCopies(end - start, row)), args.toArray());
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
