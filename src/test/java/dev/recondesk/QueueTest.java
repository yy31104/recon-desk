package dev.recondesk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

class QueueTest extends HttpTest {
    static final UUID WORKSPACE = UUID.fromString("10000000-0000-4000-8000-000000000001");

    static void seed(int scale) throws IOException {
        db.execute(Files.readString(Path.of("ops/queue/fixture.sql")).replace(":scale", Integer.toString(scale)));
    }

    @Test
    void migrationBackfillsExistingKeysAndKeepsOlderWritersCompatible() {
        var upgrade = Flyway.configure().dataSource(db.getDataSource()).schemas("queue_upgrade");
        upgrade.target("3").load().migrate();
        db.execute("""
            INSERT INTO queue_upgrade.reports
                (workspace, provider, digest, payload, business_date, statement_version, matcher_revision, reconciled)
            VALUES (gen_random_uuid(), gen_random_uuid(), repeat('a',64), '{}', current_date, 1, repeat('b',40), false)
            """);
        for (String key : List.of("existing", "new")) {
            db.update("INSERT INTO queue_upgrade.pending_settlements SELECT id, ? FROM queue_upgrade.reports", key);
            if (key.equals("existing")) upgrade.target("4").load().migrate();
        }
        assertThat(db.queryForList("""
            SELECT q.provider_key FROM queue_upgrade.pending_queue q JOIN queue_upgrade.reports r
              ON q.report_id = r.id AND q.workspace = r.workspace AND q.imported_at = r.imported_at
              AND q.provider = r.provider AND q.business_date = r.business_date ORDER BY q.provider_key
            """, String.class)).containsExactly("existing", "new");
        assertThatThrownBy(() -> db.update("DELETE FROM queue_upgrade.pending_queue"))
            .isInstanceOf(DataAccessException.class);
    }

    @Test
    void failedQueueWriteRollsBackTheImport() throws Exception {
        db.execute("ALTER TABLE pending_queue ADD CONSTRAINT forced_queue_failure CHECK (false)");
        try {
            assertThat(send("/reports", fixture("unassigned")).statusCode()).isEqualTo(500);
            assertThat(count("reports") + count("pending_settlements") + count("pending_queue")).isZero();
        } finally {
            db.execute("ALTER TABLE pending_queue DROP CONSTRAINT forced_queue_failure");
        }
    }

    @Test
    void cursorPagesPreserveAllTiesEvenWhenNewerImportsArrive() throws Exception {
        seed(25);
        var caseOrder = db.queryForList("""
            SELECT id::text FROM investigations WHERE workspace=? ORDER BY created_at DESC, id
            """, String.class, WORKSPACE);
        var pendingOrder = db.queryForList("""
            SELECT report_id || '/' || provider_key FROM pending_settlements p JOIN reports r ON p.report_id=r.id
            WHERE workspace=? ORDER BY imported_at DESC, report_id, provider_key
            """, String.class, WORKSPACE);
        assertThat(caseOrder).hasSize(25);
        assertThat(pendingOrder).hasSize(25);
        var page = get("/cases?limit=7");
        var cases = new ArrayList<String>();
        var pending = new ArrayList<String>();
        assertThat(send("/reports", fixture("provider_ahead")).statusCode()).isEqualTo(201);
        assertThat(send("/reports", fixture("unassigned")).statusCode()).isEqualTo(201);
        for (int i = 1; i <= 4; i++) {
            for (var item : page.get("cases")) cases.add(item.get("id").asString());
            for (var item : page.get("pending")) {
                pending.add(item.get("reportId").asString() + "/" + item.get("providerKey").asString());
            }
            assertThat(page.has("nextCaseCursor")).isEqualTo(i < 4);
            assertThat(page.has("nextPendingCursor")).isEqualTo(i < 4);
            if (i < 4) page = get("/cases?limit=7&caseCursor=" + page.get("nextCaseCursor").asString()
                + "&pendingCursor=" + page.get("nextPendingCursor").asString());
        }
        assertThat(cases).containsExactlyElementsOf(caseOrder);
        assertThat(pending).containsExactlyElementsOf(pendingOrder);
    }

    @Test
    void listsAdvanceIndependentlyAndLimitsApplyToBoth() throws Exception {
        seed(100);
        var first = get("/cases");
        for (String key : List.of("cases", "pending")) assertThat(first.get(key).size()).isEqualTo(25);
        var nextCases = get("/cases?caseCursor=" + first.get("nextCaseCursor").asString());
        var nextPending = get("/cases?pendingCursor=" + first.get("nextPendingCursor").asString());
        assertThat(nextCases.get("cases")).isNotEqualTo(first.get("cases"));
        assertThat(nextCases.get("pending")).isEqualTo(first.get("pending"));
        assertThat(nextPending.get("cases")).isEqualTo(first.get("cases"));
        assertThat(nextPending.get("pending")).isNotEqualTo(first.get("pending"));
        var full = get("/cases?limit=100");
        assertThat(full.size()).isEqualTo(2);
        for (String key : List.of("cases", "pending")) assertThat(full.get(key).size()).isEqualTo(100);
    }

    @Test
    void rejectsMalformedMissingAndForeignAnchors() throws Exception {
        seed(25);
        var first = get("/cases?limit=1");
        String cases = first.get("nextCaseCursor").asString();
        String pending = first.get("nextPendingCursor").asString();
        for (String query : List.of("limit=0", "limit=-1", "limit=101", "limit=1.5", "caseCursor=",
                "pendingCursor=bad!", "caseCursor=" + pending, "pendingCursor=" + cases,
                "caseCursor=" + QueueReader.cursor(UUID.randomUUID(), null))) {
            assertThat(send("/cases?" + query, null).statusCode()).as(query).isEqualTo(400);
        }
        for (String query : List.of("caseCursor=" + cases, "pendingCursor=" + pending)) {
            assertThat(sendAs("reviewer-other", "/cases?" + query, null).statusCode()).isEqualTo(400);
        }
        var other = json.readTree(sendAs("reviewer-other", "/cases", null).body());
        assertThat(other.get("cases").size()).isEqualTo(5);
        assertThat(other.get("pending").size()).isEqualTo(5);
    }
}
