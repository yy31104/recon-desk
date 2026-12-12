package dev.recondesk;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.RepetitionInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

class OwnershipTest extends HttpTest {
    private static final String ALEX = "reviewer-alex", SAM = "reviewer-sam", OTHER = "reviewer-other";
    private static final String REASON = "Provider evidence reviewed against the missing journal.";

    private record CaseRef(UUID id, String report) {
        String path() { return "/cases/" + id; }
        String claim() { return request(report, 0); }
        String decision(int version, String outcome) {
            return json.readTree(request(report, version)).asObject()
                .put("decision", outcome).put("reason", REASON).toString();
        }
    }

    private static String request(String report, int version) {
        return json.createObjectNode().put("reportId", report).put("version", version).toString();
    }

    private static String expect(int status, String user, String path, String body) throws Exception {
        var reply = sendAs(user, path, body);
        assertThat(reply.statusCode()).as("%s %s", user, path).isEqualTo(status);
        return reply.body();
    }

    private static CaseRef open(String source) throws Exception {
        String report = json.readTree(expect(201, ALEX, "/reports", source)).get("id").asString();
        var cases = get("/cases").get("cases");
        assertThat(cases.size()).isOne();
        var item = cases.get(0);
        assertThat(item.get("state").asString()).isEqualTo("OPEN");
        assertThat(item.get("version").asInt()).isZero();
        assertThat(item.get("owner").isNull()).isTrue();
        return new CaseRef(UUID.fromString(item.get("id").asString()), report);
    }

    private static CaseRef openWithTwoObservations() throws Exception {
        var report = json.readTree(fixture("provider_ahead"));
        var issues = report.get("issues").asArray();
        issues.add(issues.get(0).deepCopy().asObject().put("expected", 2));
        return open(report.toString());
    }

    private static String withOrdinal(String body, int ordinal) {
        return json.readTree(body).asObject().put("ordinal", ordinal).toString();
    }

    @Test
    void evidenceSelectionRejectsAmbiguousAndMissingRowsAtomically() throws Exception {
        var c = openWithTwoObservations();
        String decision = json.readTree(c.decision(1, "ESCALATED")).asObject().put("evidenceRevision", 2).toString();
        for (int version = 0; version <= 1; version++) {
            String path = c.path() + (version == 0 ? "/claim" : "/decisions");
            String body = version == 0 ? c.claim() : decision;
            var before = get(c.path());
            var events = get(c.path() + "/history");
            for (String invalid : List.of(body, withOrdinal(body, 2), withOrdinal(body, -1))) {
                expect(400, ALEX, path, invalid);
                assertThat(get(c.path())).isEqualTo(before);
                assertThat(get(c.path() + "/history")).isEqualTo(events);
            }
            expect(200, ALEX, path, withOrdinal(body, version));
        }
        assertThat(db.queryForList("SELECT ordinal FROM case_events WHERE case_id=? ORDER BY version",
            Integer.class, c.id())).containsExactly(0, 1);
    }

    @Test
    void evidenceSelectionRoundTripsThroughDetailAndHistory() throws Exception {
        var c = openWithTwoObservations();
        var observations = get(c.path()).get("observations");
        assertThat(observations.size()).isEqualTo(2);
        assertThat(observations.at("/0/ordinal").asInt(-1)).isZero();
        assertThat(observations.at("/1/ordinal").asInt(-1)).isOne();
        assertThat(observations.at("/1/expected").asInt()).isEqualTo(2);
        expect(200, ALEX, c.path() + "/claim", withOrdinal(c.claim(), 1));
        expect(200, ALEX, c.path() + "/decisions", json.readTree(withOrdinal(c.decision(1, "ESCALATED"), 0))
            .asObject().put("evidenceRevision", 2).toString());
        var events = get(c.path() + "/history");
        assertThat(events.at("/0/ordinal").asInt(-1)).isOne();
        assertThat(events.at("/1/ordinal").asInt(-1)).isZero();
        assertThat(db.queryForList("SELECT ordinal FROM case_events WHERE case_id=? ORDER BY version",
            Integer.class, c.id())).containsExactly(1, 0);
    }

    @RepeatedTest(20)
    void simultaneousClaimsHaveOneCommittedWinner(RepetitionInfo run) throws Exception {
        // HttpTest truncates the tables before each repetition, so every case starts at version 0.
        var c = open(fixture("provider_ahead"));
        String claim = c.claim();
        var replies = race(() -> sendAs(ALEX, c.path() + "/claim", claim),
                           () -> sendAs(SAM, c.path() + "/claim", claim));
        int alex = replies.getFirst().statusCode(), sam = replies.getLast().statusCode();
        var row = db.queryForMap("SELECT state, owner, version FROM investigations WHERE id=?", c.id());
        var events = db.queryForList(
            "SELECT state, actor, version, report_id FROM case_events WHERE case_id=?", c.id());
        System.out.printf("Claim race %02d case=%s alex=%d sam=%d owner=%s events=%d%n",
            run.getCurrentRepetition(), c.id(), alex, sam, row.get("owner"), events.size());

        assertThat(List.of(alex, sam)).containsExactlyInAnyOrder(200, 409);
        String winner = alex == 200 ? ALEX : SAM;
        var summary = json.readTree((alex == 200 ? replies.getFirst() : replies.getLast()).body());
        assertThat(summary.get("owner").asString()).isEqualTo(winner);
        assertThat(count("investigations")).isOne();
        assertThat(row).containsEntry("state", "CLAIMED").containsEntry("owner", winner).containsEntry("version", 1);
        assertThat(events).hasSize(1);
        assertThat(events.getFirst()).containsEntry("state", "CLAIMED").containsEntry("actor", winner)
            .containsEntry("version", 1).containsEntry("report_id", UUID.fromString(c.report()));
    }

    @Test
    void authenticationAndWorkspaceBoundariesGuardReadsAndWrites() throws Exception {
        var c = open(fixture("provider_ahead"));
        String path = c.path(), source = "/reports/" + c.report();
        var before = get(path);
        expect(401, null, "/cases", null);
        // The CSRF filter rejects a tokenless browser POST before authorization.
        expect(403, null, path + "/claim", c.claim());
        assertThat(get("/me").get("username").asString()).isEqualTo(ALEX);
        for (String endpoint : List.of(path, path + "/history", source)) {
            expect(200, "viewer", endpoint, null);
            expect(404, OTHER, endpoint, null);
        }
        expect(403, "viewer", "/reports", fixture("same_day"));
        expect(403, "viewer", path + "/claim", c.claim());
        expect(403, OTHER, "/reports", fixture("same_day"));
        expect(404, OTHER, path + "/claim", c.claim());
        expect(400, ALEX, path + "/claim", json.readTree(c.claim()).asObject().put("owner", SAM).toString());
        expect(400, ALEX, path + "/claim", json.readTree(c.claim()).asObject().put("version", 0.1).toString());
        assertThat(count("reports")).isOne();
        assertThat(get(path)).isEqualTo(before);
        assertThat(count("case_events")).isZero();

        expect(201, ALEX, "/reports", fixture("unassigned"));
        var otherQueue = json.readTree(expect(200, OTHER, "/cases", null));
        assertThat(otherQueue.get("cases").size()).isZero();
        assertThat(otherQueue.get("pending").size()).isZero();
    }

    @Test
    void onlyTheCurrentOwnerMayDecideWithLinkedEvidenceAndTheCurrentVersion() throws Exception {
        var c = open(fixture("provider_ahead"));
        String claim = c.path() + "/claim", decide = c.path() + "/decisions", history = c.path() + "/history";
        String unrelated = json.readTree(expect(201, ALEX, "/reports", fixture("same_day"))).get("id").asString();
        expect(400, ALEX, claim, request(unrelated, 0));
        expect(409, ALEX, decide, c.decision(0, "RESOLVED"));
        assertThat(count("case_events")).isZero();
        expect(200, ALEX, claim, c.claim());
        var claimed = get(c.path());
        var firstEvent = get(history);
        String body = c.decision(1, "ESCALATED");
        expect(409, SAM, claim, request(c.report(), 1));
        expect(409, SAM, decide, body);
        expect(409, ALEX, decide, c.decision(0, "ESCALATED"));
        expect(403, "viewer", decide, body);
        expect(404, OTHER, decide, body);
        expect(400, ALEX, decide, body.replace(c.report(), unrelated));
        expect(400, ALEX, decide, body.replace(REASON, "   "));
        expect(400, ALEX, decide, json.readTree(body).asObject().put("actor", SAM).toString());
        expect(400, ALEX, decide, json.readTree(body).asObject().put("decision", 0).toString());
        assertThat(get(c.path())).isEqualTo(claimed);
        assertThat(get(history)).isEqualTo(firstEvent);

        var escalated = json.readTree(expect(200, ALEX, decide, body));
        assertThat(escalated.get("state").asString()).isEqualTo("ESCALATED");
        assertThat(escalated.get("version").asInt()).isEqualTo(2);
        expect(409, ALEX, decide, c.decision(2, "RESOLVED"));
        assertThat(get(c.path()).get("investigation")).isEqualTo(escalated);
        assertThat(get(history).at("/1/state").asString()).isEqualTo("ESCALATED");
        assertThat(count("case_events")).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void failedAuditInsertRollsBackClaimOrDecision(int version) throws Exception {
        var c = open(fixture("provider_ahead"));
        if (version == 1) expect(200, ALEX, c.path() + "/claim", c.claim());
        String path = c.path() + (version == 0 ? "/claim" : "/decisions");
        String body = version == 0 ? c.claim() : c.decision(1, "RESOLVED");
        var before = get(c.path());
        var history = get(c.path() + "/history");
        db.execute("ALTER TABLE case_events ADD CONSTRAINT forced_audit_failure CHECK (false) NOT VALID");
        try {
            var failed = sendAs(ALEX, path, body);
            assertThat(failed.statusCode()).isEqualTo(500);
            var incident = UUID.fromString(failed.headers().firstValue("X-Incident-Id").orElseThrow());
            var failure = json.readTree(failed.body());
            assertThat(failure.size()).isEqualTo(2);
            assertThat(failure.get("code").asString()).isEqualTo("STORAGE_FAILURE");
            assertThat(failure.get("incidentId").asString()).isEqualTo(incident.toString());
            assertThat(get(c.path())).isEqualTo(before);
            assertThat(get(c.path() + "/history")).isEqualTo(history);
            assertThat(count("case_events")).isEqualTo(version);
        } finally {
            db.execute("ALTER TABLE case_events DROP CONSTRAINT forced_audit_failure");
        }
        expect(200, ALEX, path, body);
        assertThat(count("case_events")).isEqualTo(version + 1);
    }

    @Test
    void resolutionSurvivesRestartAndLateEvidence() throws Exception {
        String older = fixture("provider_ahead");
        var newer = json.readTree(older).asObject().put("statement_version", 2);
        newer.get("inputs").asObject().put("statement_version", 2);
        var c = open(newer.toString());
        expect(200, SAM, c.path() + "/claim", c.claim());
        expect(200, SAM, c.path() + "/decisions", c.decision(1, "RESOLVED"));
        var detail = get(c.path());
        var history = get(c.path() + "/history");
        assertThat(detail.at("/investigation/state").asString()).isEqualTo("RESOLVED");
        assertThat(detail.at("/investigation/version").asInt()).isEqualTo(2);
        assertThat(history.size()).isEqualTo(2);
        for (int i = 0; i < 2; i++) {
            var event = history.get(i);
            assertThat(event.get("state").asString()).isEqualTo(i == 0 ? "CLAIMED" : "RESOLVED");
            assertThat(event.get("version").asInt()).isEqualTo(i + 1);
            assertThat(event.get("actor").asString()).isEqualTo(SAM);
            assertThat(event.get("reportId").asString()).isEqualTo(c.report());
            Instant.parse(event.get("occurredAt").asString());
        }
        assertThat(history.at("/1/reason").asString()).isEqualTo(REASON);

        var previous = app;
        String container = postgres.getContainerId();
        stop();
        start();
        assertThat(app).isNotSameAs(previous);
        assertThat(postgres.getContainerId()).isEqualTo(container);
        assertThat(get(c.path())).isEqualTo(detail);
        assertThat(get(c.path() + "/history")).isEqualTo(history);

        var late = json.readTree(expect(201, ALEX, "/reports", older));
        var after = get(c.path());
        assertThat(after.get("investigation")).isEqualTo(detail.get("investigation"));
        assertThat(after.get("observations").size()).isEqualTo(2);
        assertThat(after.at("/observations/0/reportId")).isEqualTo(late.get("id"));
        assertThat(after.at("/observations/0/statementVersion").asInt()).isOne();
        assertThat(after.at("/observations/1")).isEqualTo(detail.at("/observations/0"));
        assertThat(count("investigations")).isOne();
        assertThat(get(c.path() + "/history")).isEqualTo(history);
    }
}
