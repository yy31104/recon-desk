package dev.recondesk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

class ReviewChangeTest {
    private static final UUID ID = UUID.fromString("40000000-0000-4000-8000-000000000003");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @ParameterizedTest
    @ValueSource(strings = {"CLAIMED", "RESOLVED", "ESCALATED"})
    void readsAndWritesTheOriginalThreeFieldEvent(String state) throws Exception {
        int version = state.equals("CLAIMED") ? 1 : 2;
        String wire = """
            {"caseId":"%s","version":%d,"state":"%s"}
            """.formatted(ID, version, state);
        var decoded = ReviewChange.decode(wire.getBytes(StandardCharsets.UTF_8));
        assertThat(decoded).isEqualTo(new ReviewChange(ID, version, InvestigationState.valueOf(state)));
        assertThat(JSON.readTree(JSON.writeValueAsBytes(decoded))).isEqualTo(JSON.readTree(wire));
    }

    @Test
    void openingACaseProducesNoReviewEventType() {
        String wire = """
            {"caseId":"%s","version":0,"state":"OPEN"}
            """.formatted(ID);
        assertThatThrownBy(() -> ReviewChange.decode(wire.getBytes(StandardCharsets.UTF_8)))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
