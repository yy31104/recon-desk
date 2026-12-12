package dev.recondesk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

class EvidenceTest extends HttpTest {
    private static String upload(String raw) throws Exception {
        var response = send("/reports", raw);
        assertThat(response.statusCode()).isEqualTo(201);
        return json.readTree(response.body()).get("id").asString();
    }

    private static String path(String objectId) {
        return "/cases/" + db.queryForObject("SELECT id FROM investigations WHERE object_id=?", UUID.class, objectId);
    }

    @Test
    void originalIndexAndAuditOrdinalRemainDistinctAcrossPageAndFocus() throws Exception {
        var source = json.readTree(fixture("provider_ahead"));
        var issues = source.get("issues").asArray();
        var z = issues.get(0).asObject().put("object_id", "z");
        issues.add(z.deepCopy().put("object_id", "a"));
        issues.add(z.deepCopy().put("expected", 3));
        String report = upload(source.toString());
        var first = get(path("z") + "?limit=1&focusReportId=" + report + "&focusOrdinal=2");
        assertThat(first.get("evidenceRevision").asLong()).isEqualTo(2);
        assertThat(first.get("observations").size()).isOne();
        assertThat(first.at("/observations/0/ordinal").asInt()).isOne();
        assertThat(first.at("/observations/0/sourceIndex").asInt(-1)).isZero();
        assertThat(first.at("/focused/ordinal").asInt()).isEqualTo(2);
        assertThat(first.at("/focused/sourceIndex").asInt()).isEqualTo(2);
        assertThat(first.at("/focused/expected").asInt()).isEqualTo(3);
        var a = get(path("a"));
        assertThat(a.at("/observations/0/ordinal").asInt(-1)).isZero();
        assertThat(a.at("/observations/0/sourceIndex").asInt()).isOne();
        String cursor = first.get("nextCursor").asString();
        var second = get(path("z") + "?limit=1&cursor=" + cursor + "&focusReportId=" + report + "&focusOrdinal=2");
        assertThat(second.has("focused") || second.has("nextCursor")).isFalse();
        assertThat(second.at("/observations/0")).isEqualTo(first.get("focused"));
        assertThat(send(path("a") + "?cursor=" + cursor, null).statusCode()).isEqualTo(400);
        assertThat(sendAs("reviewer-other", path("z") + "?cursor=" + cursor, null).statusCode()).isEqualTo(404);
        for (String invalid : List.of("limit=0", "limit=101", "cursor=", "cursor=!bad", "cursor=" + "a".repeat(65),
                "focusOrdinal=1", "focusReportId=" + report, "focusReportId=" + report + "&focusOrdinal=-1",
                "focusReportId=" + report + "&focusOrdinal=0", "focusReportId=" + UUID.randomUUID() + "&focusOrdinal=1")) {
            assertThat(send(path("z") + "?" + invalid, null).statusCode()).as(invalid).isEqualTo(400);
        }
    }

    @Test
    void concurrentNewReportsCountOnceAndReplaysHaveNoEffect() throws Exception {
        String original = fixture("provider_ahead");
        String initialId = upload(original);
        String path = "/cases/" + get("/cases").at("/cases/0/id").asString();
        var before = get(path);
        assertThat(before.get("evidenceRevision").asLong()).isOne();
        assertThat(before.has("nextCursor") || before.has("focused")).isFalse();
        var reports = new ArrayList<String>();
        for (int version = 2; version <= 4; version++) {
            var report = json.readTree(original).asObject().put("statement_version", version);
            report.get("inputs").asObject().put("statement_version", version);
            reports.add(report.toString());
        }
        var distinct = race(() -> upload(reports.get(0)), () -> upload(reports.get(1)));
        assertThat(distinct).doesNotHaveDuplicates();
        var duplicate = race(() -> send("/reports", reports.get(2)), () -> send("/reports", reports.get(2)));
        assertThat(duplicate).extracting(r -> r.statusCode()).containsExactlyInAnyOrder(200, 201);
        var now = get(path + "?limit=2&focusReportId=" + initialId + "&focusOrdinal=0");
        assertThat(now.get("focused")).isEqualTo(before.at("/observations/0"));
        assertThat(now.get("evidenceRevision").asLong()).isEqualTo(4);
        assertThat(now.get("investigation")).isEqualTo(before.get("investigation"));
        assertThat(count("observations")).isEqualTo(4);
        assertThat(count("observation_order")).isEqualTo(4);
        assertThat(count("case_events")).isZero();

        var oldTail = get(path + "?cursor=" + now.get("nextCursor").asString());
        String latest = upload(original + "\n");
        var continued = get(path + "?cursor=" + now.get("nextCursor").asString());
        assertThat(continued.get("observations")).isEqualTo(oldTail.get("observations"));
        assertThat(continued.get("evidenceRevision").asLong()).isEqualTo(5);
        assertThat(get(path).at("/observations/0/reportId").asString()).isEqualTo(latest);
    }

    @Test
    void batchedRowsPreserveIdentityAndLateFailuresUndoEveryBatch() throws Exception {
        var source = json.readTree(fixture("provider_ahead"));
        var issues = source.get("issues").asArray();
        for (int i = 1; i < 257; i++) issues.add(issues.get(0).asObject().deepCopy().put("expected", i));
        db.execute("""
            CREATE TABLE bump_trace (revision bigint);
            CREATE FUNCTION trace_bump() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN INSERT INTO bump_trace VALUES (NEW.evidence_revision); RETURN NULL; END;
            $$;
            CREATE TRIGGER count_bumps AFTER UPDATE OF evidence_revision ON investigations
                FOR EACH ROW EXECUTE FUNCTION trace_bump();
            """);
        try {
            upload(source.toString());
            assertThat(db.queryForList("SELECT revision FROM bump_trace ORDER BY revision", Long.class))
                .containsExactly(128L, 256L, 257L);
            String path = "/cases/" + get("/cases").at("/cases/0/id").asString() + "?limit=100";
            var page = get(path);
            int seen = 0;
            while (true) {
                assertThat(page.get("evidenceRevision").asLong()).isEqualTo(257);
                assertThat(page.get("observations").size()).isEqualTo(Math.min(100, 257 - seen));
                for (var row : page.get("observations")) {
                    assertThat(row.get("ordinal").asInt()).isEqualTo(seen);
                    assertThat(row.get("sourceIndex").asInt()).isEqualTo(seen++);
                }
                if (!page.has("nextCursor")) break;
                page = get(path + "&cursor=" + page.get("nextCursor").asString());
            }
            assertThat(seen).isEqualTo(257);
            db.execute("ALTER TABLE observations ADD CONSTRAINT late_failure CHECK(ordinal < 200) NOT VALID");
            assertThat(send("/reports", source + "\n").statusCode()).isEqualTo(500);
            assertThat(count("reports")).isOne();
            assertThat(count("observations")).isEqualTo(257);
            assertThat(count("observation_order")).isEqualTo(257);
            assertThat(count("bump_trace")).isEqualTo(3);
            assertThat(get(path).get("evidenceRevision").asLong()).isEqualTo(257);
        } finally {
            db.execute("""
                ALTER TABLE observations DROP CONSTRAINT IF EXISTS late_failure;
                DROP TRIGGER count_bumps ON investigations;
                DROP FUNCTION trace_bump();
                DROP TABLE bump_trace;
                """);
        }
    }

    @Test
    void evidenceInsertLocksTheInvestigationAndRollsBackTogether() throws Exception {
        upload(fixture("provider_ahead"));
        String path = "/cases/" + get("/cases").at("/cases/0/id").asString();
        var before = get(path);
        try (var writer = db.getDataSource().getConnection(); var other = db.getDataSource().getConnection();
             var statement = writer.createStatement(); var contender = other.createStatement()) {
            writer.setAutoCommit(false);
            statement.executeUpdate("""
                INSERT INTO observations (workspace, provider, report_id, ordinal, case_id, expected, actual, refs)
                SELECT workspace, provider, report_id, 1, case_id, expected, actual, refs FROM observations
                """);
            try (var rows = statement.executeQuery("SELECT evidence_revision FROM investigations")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isEqualTo(2);
            }
            assertThatExceptionOfType(SQLException.class)
                .isThrownBy(() -> contender.execute("SELECT id FROM investigations FOR NO KEY UPDATE NOWAIT"))
                .satisfies(e -> assertThat(e.getSQLState()).isEqualTo("55P03"));
            assertThat(get(path)).isEqualTo(before);
            writer.rollback();
        }
        assertThat(get(path)).isEqualTo(before);
        assertThat(count("observation_order")).isOne();
    }

    @Test
    void v5BackfillPreservesPriorAuditRowsAndAcceptsAnOlderWriter() {
        var upgrade = Flyway.configure().dataSource(db.getDataSource()).schemas("evidence_upgrade");
        upgrade.target("5").load().migrate();
        db.execute("""
            INSERT INTO evidence_upgrade.reports
                (workspace, provider, digest, payload, business_date, statement_version, matcher_revision, reconciled)
            VALUES (gen_random_uuid(), gen_random_uuid(), repeat('a',64), '{}', current_date, 1, repeat('b',40), false);
            INSERT INTO evidence_upgrade.investigations
                (workspace, provider, scope, category, field, object_id, state, owner, version)
            SELECT workspace, provider, 'INVENTORY', 'MISSING_INTERNAL', 'journal_count', 'legacy', 'CLAIMED', 'alex', 1
            FROM evidence_upgrade.reports;
            """);
        String insert = """
            INSERT INTO evidence_upgrade.observations
                (workspace, provider, report_id, ordinal, case_id, expected, actual, refs)
            SELECT r.workspace, r.provider, r.id, ?, i.id, '1', '0', '[]'
            FROM evidence_upgrade.reports r CROSS JOIN evidence_upgrade.investigations i
            """;
        db.update(insert, 0);
        db.update(insert, 1);
        db.execute("""
            INSERT INTO evidence_upgrade.case_events (case_id, version, state, actor, report_id, ordinal)
            SELECT case_id, 1, 'CLAIMED', 'alex', report_id, ordinal FROM evidence_upgrade.observations WHERE ordinal=1
            """);
        var event = db.queryForMap("SELECT * FROM evidence_upgrade.case_events");
        upgrade.target("6").load().migrate();
        String revision = "SELECT evidence_revision FROM evidence_upgrade.investigations";
        assertThat(db.queryForObject(revision, Long.class)).isEqualTo(2);
        db.update(insert, 2);
        assertThat(db.queryForObject(revision, Long.class)).isEqualTo(3);
        assertThat(count("evidence_upgrade.observation_order")).isEqualTo(3);
        assertThat(count("evidence_upgrade.observations WHERE source_index IS NULL")).isEqualTo(3);
        assertThat(db.queryForMap("SELECT * FROM evidence_upgrade.case_events")).isEqualTo(event);
        upgrade.target("8").load().migrate();
        assertThat(db.queryForMap("SELECT * FROM evidence_upgrade.case_events"))
            .containsAllEntriesOf(event).containsEntry("evidence_revision", null);
    }

    @Test
    void deepSeekCrossesLargeTimestampTiesWithoutScanningAllObservations() throws Exception {
        UUID workspace = UUID.fromString(json.readTree(fixture("provider_ahead")).get("workspace_id").asString());
        UUID id = db.queryForObject("""
            INSERT INTO investigations (workspace, provider, scope, category, field, object_id)
            VALUES (?, gen_random_uuid(), 'INVENTORY', 'MISSING_INTERNAL', 'journal_count', 'scale') RETURNING id
            """, UUID.class, workspace);
        db.execute("""
            INSERT INTO reports (id, workspace, provider, imported_at, business_date, digest, payload,
                                 matcher_revision, statement_version, reconciled)
            SELECT md5('r'||n)::uuid, i.workspace, i.provider,
                   timestamptz '2026-03-29 03:00:00.123456+00' - ((n-1)/500)*interval '1 second',
                   current_date, repeat(md5('r'||n),2), '{}', repeat('a',40), 1, false
            FROM investigations i CROSS JOIN generate_series(1,2000) n;
            INSERT INTO observations (workspace, provider, report_id, ordinal, case_id, expected, actual, refs)
            SELECT r.workspace, r.provider, r.id, k, i.id, to_jsonb(k), '0', '[]'
            FROM reports r CROSS JOIN investigations i CROSS JOIN generate_series(0,24) k;
            ANALYZE reports;
            ANALYZE observations;
            ANALYZE observation_order;
            """);
        // An independent full sort is the test oracle. The API only seeks from the anchor.
        var expected = db.query("""
            SELECT o.report_id, o.ordinal FROM observations o JOIN reports r ON r.id = o.report_id
            ORDER BY r.imported_at DESC, o.report_id, o.ordinal OFFSET 37489 LIMIT 26
            """, (rs, n) -> new EvidenceReader.Anchor(rs.getObject(1, UUID.class), rs.getInt(2)));
        var anchor = expected.removeFirst();
        var args = new MapSqlParameterSource("workspace", workspace).addValue("caseId", id)
            .addValue("report", anchor.report()).addValue("ordinal", anchor.ordinal()).addValue("size", 26);
        var sql = new NamedParameterJdbcTemplate(db);
        args.addValue("at", sql.queryForObject(EvidenceReader.KEYS.anchor(), args, Timestamp.class));
        for (String query : List.of(EvidenceReader.FIRST, EvidenceReader.AFTER)) {
            String plan = String.join("\n", sql.queryForList("EXPLAIN (ANALYZE, BUFFERS, TIMING OFF) " + query,
                args, String.class));
            System.out.println(plan);
            assertThat(plan).contains("observation_order_by_case")
                .doesNotContain("Seq Scan on observation_order", "Seq Scan on observations", "Seq Scan on reports");
        }
        var page = get("/cases/" + id + "?cursor=" + anchor.cursor());
        assertThat(page.get("evidenceRevision").asLong()).isEqualTo(50_000);
        assertThat(page.get("nextCursor").asString()).isEqualTo(expected.getLast().cursor());
        var actual = new ArrayList<EvidenceReader.Anchor>();
        for (var row : page.get("observations")) {
            assertThat(row.get("sourceIndex").isNull()).isTrue();
            actual.add(new EvidenceReader.Anchor(UUID.fromString(row.get("reportId").asString()), row.get("ordinal").asInt()));
        }
        assertThat(actual).containsExactlyElementsOf(expected);
    }
}
