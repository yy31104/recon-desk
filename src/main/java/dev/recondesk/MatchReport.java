package dev.recondesk;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

record MatchReport(UUID workspace, UUID provider, LocalDate businessDate, long statementVersion,
                   String matcherRevision, boolean reconciled, List<Issue> issues, List<String> pending) {
    record Issue(String scope, String category, String objectId, String field,
                 JsonNode expected, JsonNode actual, JsonNode refs) {}

    private static final JsonMapper JSON = JsonMapper.builder()
        .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .build();
    private static final ZoneId WARSAW = ZoneId.of("Europe/Warsaw");
    private static final String UUID_TEXT = "[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}";
    private static final Pattern ID = Pattern.compile(UUID_TEXT);
    private static final Pattern PROVIDER_KEY = Pattern.compile("v1(?:\\." + UUID_TEXT + "){3}");
    private static final Set<String> CATEGORIES = Set.of(
        "MISSING_INTERNAL", "UNEXPECTED_INTERNAL", "DUPLICATE_EFFECT", "WRONG_OWNER",
        "WRONG_AMOUNT", "CURRENCY_MISMATCH", "MISSING_PROVIDER", "UNEXPECTED_PROVIDER",
        "TIMING_ONLY", "FEE_MISMATCH", "AMBIGUOUS_GROUP", "INPUT_CONTRADICTION");

    static MatchReport parse(byte[] raw) {
        try {
            check(raw != null);
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString();
            return read(JSON.readTree(text));
        } catch (CharacterCodingException | JacksonException | IllegalArgumentException | DateTimeException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid LedgerOps match report");
        }
    }

    private static MatchReport read(JsonNode root) {
        check(root != null && root.isObject() && !root.has("result"));
        check("COMPLETE".equals(key(root.path("status"))) && flag(root, "usable"));
        check(number(root, "report_version") == 1 && number(root, "parser_version") == 1);
        check("ledgerops.reconciliation.v1".equals(key(root.path("rule_version"))));
        check("COMPLETE_PINNED_WORKSPACE_INPUTS".equals(key(root.path("inventory_scope"))));
        check("EXPLICIT_SELECTED_BUSINESS_DAY".equals(key(root.path("settlement_scope"))));

        JsonNode inputs = root.path("inputs");
        for (String name : List.of("workspace_id", "provider_namespace", "business_date", "timezone",
                                   "statement_version", "parser_version", "rule_version")) {
            check(root.path(name).equals(inputs.path(name)));
        }
        UUID workspace = uuid(root.path("workspace_id"));
        UUID provider = uuid(root.path("provider_namespace"));
        long version = number(root, "statement_version");
        check(version >= 1 && version <= Integer.MAX_VALUE);
        LocalDate day = businessDay(root, inputs);
        String revision = validateInputs(inputs);

        List<Issue> issues = array(root, "issues").values().stream().map(MatchReport::issue).toList();
        Set<String> matched = keys(root, "matched_provider_keys", PROVIDER_KEY);
        Set<String> unmatched = keys(root, "unmatched_provider_keys", PROVIDER_KEY);
        Set<String> pending = keys(root, "unsettled_provider_keys", PROVIDER_KEY);
        check(Collections.disjoint(matched, unmatched));
        check(pending.stream().allMatch(k -> matched.contains(k) || unmatched.contains(k)));
        Set<String> unresolved = keys(root, "unresolved_payout_ids", ID);
        check(keys(root, "workspace_unresolved_payout_ids", ID).containsAll(unresolved));

        // A timing difference prevents reconciliation without making settlement incomplete.
        boolean settled = pending.isEmpty() && issues.stream().noneMatch(i ->
            i.scope().equals("SETTLEMENT_WINDOW") && !i.category().equals("TIMING_ONLY"));
        check(flag(root, "settlement_complete") == settled);
        boolean groupsMatched = true;
        Set<String> groupIds = new LinkedHashSet<>();
        for (JsonNode group : array(root, "groups")) {
            validateGroup(group, groupIds);
            groupsMatched &= flag(group, "matched");
        }
        boolean healthy = flag(root.path("internal_verification"), "healthy");
        boolean reconciled = unmatched.isEmpty() && groupsMatched && issues.isEmpty()
            && healthy && unresolved.isEmpty() && settled;
        check(flag(root, "reconciled") == reconciled);
        return new MatchReport(workspace, provider, day, version, revision, reconciled, issues, List.copyOf(pending));
    }

    private static LocalDate businessDay(JsonNode root, JsonNode inputs) {
        check(WARSAW.getId().equals(key(root.path("timezone"))));
        String date = key(root.path("business_date"));
        LocalDate day = LocalDate.parse(date);
        check(date.length() == 10 && day.getYear() > 0 && day.isBefore(LocalDate.of(9999, 12, 31)));
        JsonNode window = root.path("window");
        check(window.path("start_inclusive").equals(inputs.path("start_inclusive")));
        check(window.path("end_exclusive").equals(inputs.path("end_exclusive")));
        check(day.atStartOfDay(WARSAW).toInstant().toString().equals(key(window.path("start_inclusive"))));
        check(day.plusDays(1).atStartOfDay(WARSAW).toInstant().toString().equals(key(window.path("end_exclusive"))));
        return day;
    }

    private static String validateInputs(JsonNode inputs) {
        check(number(inputs, "manifest_version") == 1);
        uuid(inputs.path("export_id"));
        flag(inputs, "dirty");
        flag(inputs, "ledger_source_dirty");
        number(inputs, "effect_watermark");
        number(inputs, "assignment_watermark");
        check(key(inputs.path("statement_key_id")).matches("[A-Za-z0-9_.-]{1,64}"));
        check(key(inputs.path("ledger_source_code_revision")).matches("[0-9a-f]{40}"));
        String revision = key(inputs.path("code_revision"));
        check(revision.matches("[0-9a-f]{40}"));
        for (String name : List.of("ledger_manifest", "ledger_data", "statement")) {
            JsonNode reference = inputs.path("inputs").path(name);
            check(number(reference, "bytes") > 0);
            check(key(reference.path("sha256")).matches("[0-9a-f]{64}"));
        }
        return revision;
    }

    private static void validateGroup(JsonNode group, Set<String> ids) {
        String groupId = key(group.path("group_id"));
        check(groupId.matches("[0-9a-f]{64}") && ids.add(groupId));
        JsonNode parts = array(group, "group_key");
        check(parts.size() == 5);
        uuid(parts.get(0));
        uuid(parts.get(1));
        check(key(parts.get(2)).matches("[A-Z]{3}"));
        uuid(parts.get(3));
        key(parts.get(4));
        JsonNode rows = array(group, "row_ids");
        check(!rows.isEmpty());
        rows.forEach(MatchReport::uuid);
        // Keep duplicate group membership when the matcher itself flags an ambiguity.
        for (var member : array(group, "provider_keys")) check(PROVIDER_KEY.matcher(key(member)).matches());
        for (String amount : List.of("principal_minor", "fee_minor", "gross_minor")) {
            check(key(group.path(amount)).matches("0|[1-9][0-9]*"));
        }
    }

    private static Issue issue(JsonNode item) {
        String scope = key(item.path("scope"));
        String category = key(item.path("category"));
        check(scope.equals("INVENTORY") || scope.equals("SETTLEMENT_WINDOW"));
        check(CATEGORIES.contains(category));
        check(!category.equals("TIMING_ONLY") || scope.equals("SETTLEMENT_WINDOW"));
        JsonNode refs = array(item, "refs");
        refs.forEach(MatchReport::key);
        // required() distinguishes an omitted field from explicit JSON null.
        JsonNode expected = item.required("expected");
        JsonNode actual = item.required("actual");
        validateEvidence(expected);
        validateEvidence(actual);
        return new Issue(scope, category, key(item.path("object_id")), key(item.path("field")), expected, actual, refs);
    }

    private static void validateEvidence(JsonNode value) {
        // PostgreSQL jsonb rejects NUL and unpaired surrogate escapes even in nested fields.
        if (value.isString()) validateText(value.stringValue());
        if (value.isObject()) value.propertyNames().forEach(MatchReport::validateText);
        if (value.isContainer()) value.forEach(MatchReport::validateEvidence);
        if (value.isBigDecimal()) {
            var decimal = value.decimalValue();
            check(decimal.scale() <= 16383 && (long) decimal.precision() - decimal.scale() <= 131072);
        }
    }

    private static void validateText(String value) {
        check(value.codePoints().noneMatch(c -> c == 0 || Character.getType(c) == Character.SURROGATE));
    }

    private static String key(JsonNode value) {
        check(value.isString());
        String text = value.stringValue();
        check(!text.isBlank() && text.codePointCount(0, text.length()) <= 256);
        validateText(text);
        return text;
    }

    private static Set<String> keys(JsonNode root, String field, Pattern format) {
        Set<String> keys = new LinkedHashSet<>();
        for (JsonNode value : array(root, field)) {
            String key = key(value);
            check(format.matcher(key).matches() && keys.add(key));
        }
        return keys;
    }

    private static UUID uuid(JsonNode node) {
        String text = key(node);
        check(ID.matcher(text).matches());
        return UUID.fromString(text);
    }

    private static JsonNode array(JsonNode root, String name) {
        JsonNode node = root.path(name);
        check(node.isArray());
        return node;
    }

    private static long number(JsonNode node, String name) {
        JsonNode value = node.path(name);
        check(value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0);
        return value.longValue();
    }

    private static boolean flag(JsonNode node, String name) {
        JsonNode value = node.path(name);
        check(value.isBoolean());
        return value.booleanValue();
    }

    private static void check(boolean valid) {
        if (!valid) throw new IllegalArgumentException();
    }
}
