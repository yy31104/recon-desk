package dev.recondesk;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
class EvidenceReader {
    record Observation(UUID reportId, String digest, String matcherRevision, LocalDate businessDate,
                       long statementVersion, Instant importedAt, JsonNode expected, JsonNode actual,
                       JsonNode refs, int ordinal, Integer sourceIndex) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Detail(CaseSummary investigation, List<Observation> observations, long evidenceRevision,
                  String nextCursor, Observation focused) {}

    // First seek on the small ordering keys. Only then fetch the JSON for this page.
    static final QueueReader.Listing KEYS = new QueueReader.Listing("""
        SELECT imported_at, report_id, ordinal FROM observation_order
        WHERE workspace = :workspace AND case_id = :caseId
        """, "imported_at", "report_id, ordinal", "(report_id, ordinal) > (:report, :ordinal)", """
        SELECT imported_at FROM observation_order
        WHERE workspace = :workspace AND case_id = :caseId AND report_id = :report AND ordinal = :ordinal
        """);

    private static final String OBSERVATIONS = """
        SELECT o.report_id, r.digest, r.matcher_revision, r.business_date, r.statement_version,
               r.imported_at, o.expected, o.actual, o.refs, o.ordinal, o.source_index
        FROM observations o JOIN reports r ON r.id = o.report_id
        """;
    private static final String FOCUS = OBSERVATIONS + """
        WHERE o.workspace = :workspace AND o.case_id = :caseId AND o.report_id = :focus AND o.ordinal = :focusOrdinal
        """;
    static final String FIRST = page(KEYS.first());
    static final String AFTER = page(KEYS.after());

    private static String page(String keys) {
        // The pair is unique. Limit each lookup to keep the planner from joining
        // every report or every row of a large report before filtering by ordinal.
        return "WITH page AS MATERIALIZED (" + keys + ") " +
            "SELECT detail.* FROM page p CROSS JOIN LATERAL (" + OBSERVATIONS + """
            WHERE o.workspace = :workspace AND o.case_id = :caseId
              AND o.report_id = p.report_id AND o.ordinal = p.ordinal
            LIMIT 1) detail
            ORDER BY p.imported_at DESC, p.report_id, p.ordinal
            """;
    }

    record Anchor(UUID report, int ordinal) {
        String cursor() {
            return Base64.getUrlEncoder().withoutPadding().encodeToString((report + ":" + ordinal).getBytes(UTF_8));
        }

        static Anchor parse(String cursor) {
            if (cursor.length() > 64) throw invalid();
            try {
                var parts = new String(Base64.getUrlDecoder().decode(cursor), UTF_8).split(":", 2);
                if (parts.length != 2) throw invalid();
                var key = new Anchor(UUID.fromString(parts[0]), Integer.parseInt(parts[1]));
                if (key.ordinal < 0 || !key.cursor().equals(cursor)) throw invalid();
                return key;
            } catch (IllegalArgumentException ex) {
                throw invalid();
            }
        }
    }

    private final NamedParameterJdbcTemplate db;
    private final Investigations cases;
    private final ObjectMapper json;

    EvidenceReader(NamedParameterJdbcTemplate db, Investigations cases, ObjectMapper json) {
        this.db = db;
        this.cases = cases;
        this.json = json;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Detail read(UUID workspace, UUID id, int limit, String cursor, UUID focusReportId, Integer focusOrdinal) {
        var item = cases.findByWorkspaceAndId(workspace, id).orElseThrow(DeskController::missing);
        if (limit < 1 || limit > 100 || (focusReportId == null) != (focusOrdinal == null)
                || (focusOrdinal != null && focusOrdinal < 0)) throw invalid();

        var args = new MapSqlParameterSource("workspace", workspace).addValue("caseId", id)
            .addValue("size", limit + 1);
        long revision = db.queryForObject("""
            SELECT evidence_revision FROM investigations WHERE workspace = :workspace AND id = :caseId
            """, args, Long.class);
        if (cursor != null) {
            var anchor = Anchor.parse(cursor);
            args.addValue("report", anchor.report()).addValue("ordinal", anchor.ordinal());
            Timestamp at = db.queryForList(KEYS.anchor(), args, Timestamp.class).stream().findFirst()
                .orElseThrow(EvidenceReader::invalid);
            args.addValue("at", at);
        }

        var rows = db.query(cursor == null ? FIRST : AFTER, args, this::observation);
        String next = null;
        if (rows.size() > limit) {
            rows.removeLast();
            var last = rows.getLast();
            next = new Anchor(last.reportId(), last.ordinal()).cursor();
        }
        Observation focused = null;
        if (focusReportId != null && rows.stream().noneMatch(o ->
                o.reportId().equals(focusReportId) && o.ordinal() == focusOrdinal)) {
            args.addValue("focus", focusReportId).addValue("focusOrdinal", focusOrdinal);
            focused = db.query(FOCUS, args, this::observation).stream().findFirst().orElseThrow(EvidenceReader::invalid);
        }
        return new Detail(item, rows, revision, next, focused);
    }

    private Observation observation(ResultSet rs, int index) throws SQLException {
        return new Observation(rs.getObject("report_id", UUID.class), rs.getString("digest"),
            rs.getString("matcher_revision"), rs.getObject("business_date", LocalDate.class),
            rs.getLong("statement_version"), rs.getTimestamp("imported_at").toInstant(),
            json.readTree(rs.getString("expected")), json.readTree(rs.getString("actual")),
            json.readTree(rs.getString("refs")), rs.getInt("ordinal"), rs.getObject("source_index", Integer.class));
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid evidence page or selection");
    }
}
