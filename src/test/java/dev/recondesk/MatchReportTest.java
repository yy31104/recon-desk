package dev.recondesk;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class MatchReportTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void requiresOneUtf8ObjectWithoutDuplicateProperties() throws IOException {
        String report = sample("provider_ahead").toString();
        reject(report.replace("\"actual\":", "\"actual\":0,\"actual\":").getBytes(UTF_8));
        reject((report + " null").getBytes(UTF_8));
        reject(report.getBytes(java.nio.charset.StandardCharsets.UTF_16));
    }

    @Test
    void checksManifestAndRepeatedFields() throws IOException {
        var report = sample("provider_ahead");
        var inputs = report.get("inputs").asObject();
        inputs.put("workspace_id", report.get("provider_namespace").stringValue());
        reject(report);
        inputs.put("workspace_id", report.get("workspace_id").stringValue());
        inputs.put("statement_version", 2);
        reject(report);
        inputs.put("statement_version", 1);
        inputs.at("/inputs/statement").asObject().put("sha256", "0".repeat(63));
        reject(report);
    }

    @Test
    void acceptsExplicitNullButRejectsMissingEvidenceAndInvalidIdentifiers() throws IOException {
        var report = sample("provider_ahead");
        var issue = report.at("/issues/0").asObject();
        issue.putNull("actual");
        assertThat(parse(report).issues().getFirst().actual().isNull()).isTrue();
        issue.remove("actual");
        reject(report);
        issue.putNull("actual");
        for (String id : List.of(" ", "a\0b", "x".repeat(257))) {
            issue.put("object_id", id);
            reject(report);
        }
    }

    @Test
    void validatesPendingAndWindowDifferencesIndependently() throws IOException {
        var pending = sample("unassigned");
        var keys = pending.get("unsettled_provider_keys").asArray();
        keys.add(keys.get(0));
        reject(pending);

        var report = sample("later_settlement");
        report.at("/issues/0").asObject().put("category", "WRONG_AMOUNT");
        reject(report);
        report.put("settlement_complete", false);
        assertThat(parse(report).reconciled()).isFalse();
    }

    @Test
    void rejectsMalformedGroupsEvenWithAMatchedFlag() throws IOException {
        var report = sample("same_day");
        var group = report.at("/groups/0").asObject();
        group.put("gross_minor", "unknown");
        reject(report);
        group.put("gross_minor", "62");
        report.get("groups").asArray().add(group.deepCopy());
        reject(report);
        report.get("groups").asArray().remove(1);
        group.remove("group_key");
        reject(report);
    }

    @Test
    void checksWarsawMidnightAcrossTheSpringClockChange() throws IOException {
        var report = sample("same_day");
        var inputs = report.get("inputs").asObject();
        report.put("business_date", "2026-03-29");
        inputs.put("business_date", "2026-03-29");
        var window = report.get("window").asObject();
        for (var node : List.of(window, inputs)) {
            node.put("start_inclusive", "2026-03-28T23:00:00Z");
            node.put("end_exclusive", "2026-03-29T22:00:00Z");
        }
        assertThat(parse(report).reconciled()).isTrue();
        for (var node : List.of(window, inputs)) node.put("end_exclusive", "2026-03-29T23:00:00Z");
        reject(report);
    }

    private static ObjectNode sample(String name) throws IOException {
        return JSON.readTree(Files.readAllBytes(Path.of("fixtures/ledgerops", name + ".json"))).asObject();
    }

    private static MatchReport parse(ObjectNode report) {
        return MatchReport.parse(JSON.writeValueAsBytes(report));
    }

    private static void reject(ObjectNode report) {
        reject(JSON.writeValueAsBytes(report));
    }

    private static void reject(byte[] bytes) {
        assertThatExceptionOfType(ResponseStatusException.class).isThrownBy(() -> MatchReport.parse(bytes))
            .satisfies(ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
    }
}
