package dev.recondesk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

class ImportTest extends HttpTest {
    @Test
    void fourOriginalReports() throws Exception {
        for (String scenario : List.of("same_day", "provider_ahead", "later_settlement", "unassigned")) {
            String body = fixture(scenario);
            var response = send("/reports", body);
            assertThat(response.statusCode()).as(scenario).isEqualTo(201);
            var receipt = json.readTree(response.body());
            assertThat(send("/reports/" + receipt.get("id").asString(), null).body()).isEqualTo(body);
            var queue = get("/cases");
            int expected = switch (scenario) { case "same_day" -> 0; case "provider_ahead" -> 1; default -> 2; };
            assertThat(queue.get("cases").size()).isEqualTo(expected);
            assertThat(queue.get("pending").size()).isEqualTo(scenario.equals("unassigned") ? 1 : 0);
        }
        var queue = get("/cases");
        assertThat(queue.at("/pending/0/providerKey")).isEqualTo(
            json.readTree(fixture("unassigned")).at("/unsettled_provider_keys/0"));
        for (var item : queue.get("cases")) {
            var evidence = get("/cases/" + item.get("id").asString()).at("/observations/0");
            boolean timing = item.get("category").asString().equals("TIMING_ONLY");
            var issue = json.readTree(fixture(timing ? "later_settlement" : "provider_ahead")).at("/issues/0");
            assertThat(item.get("category")).isEqualTo(issue.get("category"));
            assertThat(item.get("windowDate").isNull()).isEqualTo(!timing);
            assertThat(evidence.get("actual")).isEqualTo(issue.get("actual"));
            assertThat(evidence.get("expected")).isEqualTo(issue.get("expected"));
        }
        assertThat(count("reports")).isEqualTo(4);
        assertThat(count("observations")).isEqualTo(2);
    }

    @Test
    void duplicateRaceAndLaterEvidence() throws Exception {
        var body = fixture("provider_ahead");
        var replies = race(() -> send("/reports", body), () -> send("/reports", body));
        assertThat(replies).extracting(r -> r.statusCode()).containsExactlyInAnyOrder(201, 200);
        assertThat(json.readTree(replies.getFirst().body()).get("id"))
            .isEqualTo(json.readTree(replies.getLast().body()).get("id"));
        assertThat(count("reports")).isOne();
        assertThat(count("investigations")).isOne();
        assertThat(count("observations")).isOne();
        System.out.println("Import race: HTTP 200 + 201, committed reports=1 cases=1 observations=1");
        var later = json.readTree(body).deepCopy().asObject();
        later.put("statement_version", 2);
        later.get("inputs").asObject().put("statement_version", 2);
        assertThat(send("/reports", later.toString()).statusCode()).isEqualTo(201);
        assertThat(count("investigations")).isOne();
        assertThat(count("observations")).isEqualTo(2);
        assertThatThrownBy(() -> db.update("DELETE FROM observations")).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> db.update("UPDATE reports SET payload = ''")).isInstanceOf(DataAccessException.class);
    }

    @Test
    void pendingIsIndependentOfTheCaseQueue() throws Exception {
        var response = send("/reports", fixture("unassigned"));
        assertThat(response.statusCode()).isEqualTo(201);
        var receipt = json.readTree(response.body());
        assertThat(receipt.get("reconciled").asBoolean()).isFalse();
        assertThat(receipt.get("pending").asInt()).isOne();
        assertThat(get("/cases").get("cases").size()).isZero();
        assertThat(get("/cases").at("/pending/0/reportId")).isEqualTo(receipt.get("id"));
    }

    @Test
    void dayOnlySplitsSettlementIssues() throws Exception {
        for (String scenario : List.of("provider_ahead", "later_settlement")) {
            String body = fixture(scenario);
            var next = json.readTree(body).asObject();
            var day = java.time.LocalDate.parse(next.get("business_date").asString()).plusDays(1);
            var zone = java.time.ZoneId.of("Europe/Warsaw");
            for (var node : List.of(next, next.get("inputs").asObject())) {
                node.put("business_date", day.toString());
            }
            for (var node : List.of(next.get("window").asObject(), next.get("inputs").asObject())) {
                node.put("start_inclusive", day.atStartOfDay(zone).toInstant().toString());
                node.put("end_exclusive", day.plusDays(1).atStartOfDay(zone).toInstant().toString());
            }
            var replies = race(() -> send("/reports", body), () -> send("/reports", next.toString()));
            assertThat(replies).extracting(r -> r.statusCode()).containsExactly(201, 201);
            assertThat(count("investigations")).isEqualTo(scenario.equals("provider_ahead") ? 1 : 3);
        }
        assertThat(count("observations")).isEqualTo(4);
    }

    @Test
    void rejectAtomically() throws Exception {
        String body = fixture("provider_ahead");
        var missing = json.readTree(body).asObject();
        var issues = missing.get("issues").asArray();
        var invalid = issues.get(0).asObject().deepCopy();
        invalid.remove("object_id");
        issues.add(invalid);
        for (String input : List.of("{", "{}", "{\"result\":" + body + "}", body + "{}",
                missing.toString(), json.readTree(body).asObject().put("usable", false).toString(),
                json.readTree(body).asObject().put("report_version", 2).toString(),
                json.readTree(body).asObject().put("parser_version", "1").toString(),
                json.readTree(body).asObject().put("settlement_complete", false).toString())) {
            assertThat(send("/reports", input).statusCode()).isEqualTo(400);
        }
        assertThat(count("reports") + count("investigations") + count("observations")).isZero();
    }

    @Test
    void observationFailureRollsBackEarlierWrites() throws Exception {
        db.execute("ALTER TABLE observations ADD CONSTRAINT forced_failure CHECK (false)");
        try {
            assertThat(send("/reports", fixture("provider_ahead")).statusCode()).isEqualTo(500);
            assertThat(count("reports") + count("investigations") + count("observations")).isZero();
        } finally {
            db.execute("ALTER TABLE observations DROP CONSTRAINT forced_failure");
        }
    }
}
