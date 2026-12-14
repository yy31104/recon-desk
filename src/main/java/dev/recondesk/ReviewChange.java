package dev.recondesk;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

record ReviewChange(UUID caseId, int version, InvestigationState state) {
    private static final JsonMapper EVENT_JSON = JsonMapper.builder()
        .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build();

    ReviewChange {
        if (state == null || state == InvestigationState.OPEN) {
            throw new IllegalArgumentException("Expected a claim or decision");
        }
    }

    static ReviewChange decode(byte[] bytes) throws CharacterCodingException {
        var text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes));
        var node = EVENT_JSON.readTree(text.toString());
        if (node == null || !node.isObject() || node.size() != 3 || !node.path("caseId").isString()
                || !node.path("version").isIntegralNumber() || !node.path("version").canConvertToInt()
                || !node.path("state").isString()) {
            throw new IllegalArgumentException("Invalid event shape");
        }
        String key = node.get("caseId").stringValue();
        UUID id = UUID.fromString(key);
        if (!id.toString().equals(key)) throw new IllegalArgumentException("Invalid UUID");
        return new ReviewChange(id, node.get("version").intValue(),
            InvestigationState.valueOf(node.get("state").stringValue()));
    }
}
