package dev.recondesk;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@RestController
class DeskController {
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    private final ReportImporter importer;
    private final Investigations cases;
    private final JdbcTemplate db;
    private final ObjectMapper json;

    DeskController(ReportImporter importer, Investigations cases, JdbcTemplate db, ObjectMapper json) {
        this.importer = importer;
        this.cases = cases;
        this.db = db;
        this.json = json;
    }

    @PostMapping(value = "/reports", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<ReportImporter.Receipt> upload(HttpServletRequest request) throws IOException {
        byte[] raw = request.getInputStream().readNBytes(MAX_BYTES + 1);
        if (raw.length > MAX_BYTES) throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE);
        var report = MatchReport.parse(raw);
        if (!report.workspace().equals(Operator.current().workspace())) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        var receipt = importer.store(report, raw);
        return ResponseEntity.status(receipt.replay() ? HttpStatus.OK : HttpStatus.CREATED).body(receipt);
    }

    @GetMapping(value = "/reports/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    byte[] source(@PathVariable UUID id) {
        return db.queryForList("SELECT payload FROM reports WHERE workspace=? AND id=?",
                byte[].class, Operator.current().workspace(), id).stream().findFirst().orElseThrow(DeskController::missing);
    }

    record Pending(UUID reportId, UUID provider, LocalDate businessDate, String providerKey) {}
    record Queue(List<CaseSummary> cases, List<Pending> pending) {}

    @GetMapping("/cases")
    Queue queue() {
        var pending = db.query("""
            SELECT report_id, provider, business_date, provider_key
            FROM pending_settlements p JOIN reports r ON p.report_id=r.id
            WHERE workspace=? ORDER BY imported_at DESC, report_id, provider_key
            """, (rs, row) -> new Pending(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getObject(3, LocalDate.class), rs.getString(4)), Operator.current().workspace());
        return new Queue(cases.findByWorkspaceOrderByCreatedAtDescId(Operator.current().workspace()), pending);
    }

    record Observation(UUID reportId, String digest, String matcherRevision, LocalDate businessDate,
                       long statementVersion, Instant importedAt, JsonNode expected, JsonNode actual, JsonNode refs,
                       int ordinal) {}
    record Detail(CaseSummary investigation, List<Observation> observations) {}

    @GetMapping("/cases/{id}")
    Detail detail(@PathVariable UUID id) {
        var item = cases.findByWorkspaceAndId(Operator.current().workspace(), id).orElseThrow(DeskController::missing);
        var observations = db.query("""
            SELECT report_id, digest, matcher_revision, business_date, statement_version, imported_at,
                   expected, actual, refs, o.ordinal
            FROM observations o JOIN reports r ON o.report_id=r.id
            WHERE o.workspace=? AND case_id=? ORDER BY imported_at DESC, report_id, ordinal
            """, (rs, row) -> new Observation(rs.getObject(1, UUID.class), rs.getString(2),
                rs.getString(3), rs.getObject(4, LocalDate.class), rs.getLong(5),
                rs.getTimestamp(6).toInstant(), json.readTree(rs.getString(7)), json.readTree(rs.getString(8)),
                json.readTree(rs.getString(9)), rs.getInt(10)), Operator.current().workspace(), id);
        return new Detail(item, observations);
    }

    static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
