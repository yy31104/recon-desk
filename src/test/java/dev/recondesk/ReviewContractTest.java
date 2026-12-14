package dev.recondesk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ReviewContractTest extends HttpTest {
    private UUID id;
    private UUID report;
    private String path;

    @BeforeEach
    void openCase() throws Exception {
        var receipt = send("/reports", fixture("provider_ahead"));
        assertThat(receipt.statusCode()).isEqualTo(201);
        report = UUID.fromString(json.readTree(receipt.body()).get("id").asString());
        id = UUID.fromString(get("/cases").at("/cases/0/id").asString());
        path = "/cases/" + id;
    }

    @Test
    void bothServiceCallsRollBackWithoutAControllerTransaction() throws Exception {
        var me = get("/me");
        var actor = new Operator(me.get("username").asString(), me.get("role").asString(),
            UUID.fromString(me.get("workspace").asString()));
        var service = app.getBean(ReviewService.class);
        // The conditional update matches. Only the subsequent audit lookup rejects this ordinal.
        assertThatThrownBy(() -> service.claimCase(actor, id, new ReviewService.Claim(0, report, 99)))
            .isInstanceOf(ReviewRejected.class).hasMessage("INVALID_OBSERVATION");
        assertState("OPEN", 0);

        var claimed = service.claimCase(actor, id, new ReviewService.Claim(0, report, 0));
        assertThat(claimed.state()).isEqualTo(InvestigationState.CLAIMED);
        var invalid = new ReviewService.Decide(1, report, 99, 1L, ReviewDecision.RESOLVED, "Reviewed");
        assertThatThrownBy(() -> service.makeDecision(actor, id, invalid))
            .isInstanceOf(ReviewRejected.class).hasMessage("INVALID_OBSERVATION");
        assertState("CLAIMED", 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"RESOLVED", "ESCALATED"})
    void stateNamesRoundTripAndTerminalCasesStayClosed(String outcome) throws Exception {
        assertState("OPEN", 0);
        claim();
        assertState("CLAIMED", 1);
        assertThat(send(path + "/decisions", decision(1, outcome)).statusCode()).isEqualTo(200);
        assertState(outcome, 2);
        String other = outcome.equals("RESOLVED") ? "ESCALATED" : "RESOLVED";
        assertThat(send(path + "/decisions", decision(2, other)).statusCode()).isEqualTo(409);
        assertState(outcome, 2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"OPEN", "CLAIMED"})
    void nonTerminalStatesAreNotDecisionInputs(String state) throws Exception {
        claim();
        var rejected = send(path + "/decisions", decision(1, state));
        assertThat(rejected.statusCode()).isEqualTo(400);
        assertThat(json.readTree(rejected.body()).get("code").asString()).isEqualTo("INVALID_REQUEST");
        assertState("CLAIMED", 1);
    }

    private void claim() throws Exception {
        var body = json.createObjectNode().put("reportId", report.toString()).put("version", 0).put("ordinal", 0);
        assertThat(send(path + "/claim", body.toString()).statusCode()).isEqualTo(200);
    }

    private String decision(int version, String outcome) {
        return json.createObjectNode().put("reportId", report.toString()).put("ordinal", 0)
            .put("version", version).put("evidenceRevision", 1).put("decision", outcome)
            .put("reason", "Checked the ledger export").toString();
    }

    private void assertState(String name, int version) throws Exception {
        var item = get(path).get("investigation");
        assertThat(item.get("state").asString()).isEqualTo(name);
        assertThat(item.get("version").asInt()).isEqualTo(version);
        assertThat(get("/cases").at("/cases/0")).isEqualTo(item);
        assertThat(db.queryForObject("SELECT state FROM investigations WHERE id=?", String.class, id)).isEqualTo(name);
        var history = get(path + "/history");
        assertThat(history.size()).isEqualTo(version);
        if (version > 0) assertThat(history.get(version - 1).get("state").asString()).isEqualTo(name);
        assertThat(count("review_outbox")).isEqualTo(version);
    }
}
