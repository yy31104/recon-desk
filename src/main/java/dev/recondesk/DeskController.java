package dev.recondesk;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class DeskController {
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    private final ReportImporter importer;
    private final EvidenceReader evidence;
    private final QueueReader queue;
    private final JdbcTemplate db;

    DeskController(ReportImporter importer, EvidenceReader evidence, QueueReader queue, JdbcTemplate db) {
        this.importer = importer;
        this.evidence = evidence;
        this.queue = queue;
        this.db = db;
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

    @GetMapping("/cases")
    QueueReader.Page queue(@RequestParam(defaultValue = "25") int limit,
                           @RequestParam(required = false) String caseCursor,
                           @RequestParam(required = false) String pendingCursor) {
        return queue.read(Operator.current().workspace(), limit, caseCursor, pendingCursor);
    }

    @GetMapping("/cases/{id}")
    EvidenceReader.Detail detail(@PathVariable UUID id, @RequestParam(defaultValue = "25") int limit,
                                 @RequestParam(required = false) String cursor,
                                 @RequestParam(required = false) UUID focusReportId,
                                 @RequestParam(required = false) Integer focusOrdinal) {
        return evidence.read(Operator.current().workspace(), id, limit, cursor, focusReportId, focusOrdinal);
    }

    static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
