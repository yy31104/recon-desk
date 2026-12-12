package dev.recondesk;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/cases/{id}")
class ReviewController {
    private final JdbcTemplate db;
    private final Investigations cases;

    ReviewController(JdbcTemplate db, Investigations cases) {
        this.db = db;
        this.cases = cases;
    }

    record Claim(@NotNull @PositiveOrZero Integer version, @NotNull UUID reportId,
                 @PositiveOrZero Integer ordinal) {}
    enum Decision { RESOLVED, ESCALATED }
    record Decide(@NotNull @PositiveOrZero Integer version, @NotNull UUID reportId, @PositiveOrZero Integer ordinal,
                  @NotNull Decision decision, @NotBlank @Size(max = 1000) @Pattern(regexp = "[^\\x00]+") String reason) {}
    record Event(int version, String state, String actor, String reason, UUID reportId, Instant occurredAt, int ordinal) {}

    @PostMapping(value = "/claim", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Transactional
    public CaseSummary claim(@PathVariable UUID id, @Valid @RequestBody Claim request) {
        var user = Operator.current();
        int updated = db.update("""
            UPDATE investigations SET state='CLAIMED', owner=?, version=version+1
            WHERE workspace=? AND id=? AND state='OPEN' AND version=?
            """, user.username(), user.workspace(), id, request.version());
        return recordResult(user, id, updated, request.reportId(), request.ordinal(), null);
    }

    @PostMapping(value = "/decisions", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Transactional
    public CaseSummary decide(@PathVariable UUID id, @Valid @RequestBody Decide request) {
        var user = Operator.current();
        int updated = db.update("""
            UPDATE investigations SET state=?, version=version+1
            WHERE workspace=? AND id=? AND state='CLAIMED' AND owner=? AND version=?
            """, request.decision().name(), user.workspace(), id, user.username(), request.version());
        return recordResult(user, id, updated, request.reportId(), request.ordinal(), request.reason().strip());
    }

    private CaseSummary recordResult(Operator user, UUID id, int updated, UUID reportId, Integer ordinal, String reason) {
        var item = cases.findByWorkspaceAndId(user.workspace(), id).orElseThrow(DeskController::missing);
        if (updated != 1) throw new ResponseStatusException(HttpStatus.CONFLICT, "Reload this case");
        // Legacy requests may omit the ordinal only when one observation matches.
        int inserted = db.update("""
            INSERT INTO case_events (case_id, version, state, actor, reason, report_id, ordinal)
            SELECT case_id, ?, ?, ?, ?, report_id, min(ordinal)
            FROM observations WHERE workspace=? AND case_id=? AND report_id=?
              AND (CAST(? AS integer) IS NULL OR ordinal=?)
            GROUP BY case_id, report_id HAVING count(*)=1
            """, item.version(), item.state(), user.username(), reason, user.workspace(), id, reportId, ordinal, ordinal);
        if (inserted != 1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Select one matching observation");
        return item;
    }

    @GetMapping("/history")
    List<Event> history(@PathVariable UUID id) {
        var workspace = Operator.current().workspace();
        cases.findByWorkspaceAndId(workspace, id).orElseThrow(DeskController::missing);
        return db.query("""
            SELECT e.version, e.state, actor, reason, report_id, occurred_at, ordinal
            FROM case_events e JOIN investigations i ON e.case_id=i.id
            WHERE i.workspace=? AND i.id=? ORDER BY e.version
            """, (rs, row) -> new Event(rs.getInt(1), rs.getString(2), rs.getString(3),
                rs.getString(4), rs.getObject(5, UUID.class), rs.getTimestamp(6).toInstant(), rs.getInt(7)), workspace, id);
    }
}
