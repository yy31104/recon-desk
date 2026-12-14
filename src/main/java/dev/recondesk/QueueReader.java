package dev.recondesk;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class QueueReader {
    record Pending(UUID reportId, UUID provider, LocalDate businessDate, String providerKey) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Page(List<CaseSummary> cases, List<Pending> pending, String nextCaseCursor, String nextPendingCursor) {}

    static final Listing CASES = new Listing("""
        SELECT id, provider, scope, category, object_id, field, window_date, created_at, state, owner, version
        FROM investigations WHERE workspace = :workspace
        """, "created_at", "id", "id > :id",
        "SELECT created_at FROM investigations WHERE workspace = :workspace AND id = :id");

    static final Listing PENDING = new Listing("""
        SELECT report_id, provider, business_date, provider_key, imported_at
        FROM pending_queue WHERE workspace = :workspace
        """, "imported_at", "report_id, provider_key", "(report_id, provider_key) > (:id, :key)",
        "SELECT imported_at FROM pending_queue WHERE workspace = :workspace AND report_id = :id AND provider_key = :key");

    // Both indexes mix descending timestamps and ascending ties. Seek separately
    // within the anchor timestamp and below it, even for large timestamp ties.
    record Listing(String select, String time, String ties, String laterTie, String anchor) {
        String first() {
            return select + order();
        }

        String after() {
            return "(" + select + " AND " + time + " = :at AND " + laterTie + order() + ") UNION ALL ("
                + select + " AND " + time + " < :at" + order() + ")" + order();
        }

        private String order() {
            return " ORDER BY " + time + " DESC, " + ties + " LIMIT :size";
        }
    }

    private final NamedParameterJdbcTemplate db;

    QueueReader(JdbcTemplate db) {
        this.db = new NamedParameterJdbcTemplate(db);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page read(UUID workspace, int limit, String caseCursor, String pendingCursor) {
        if (limit < 1 || limit > 100) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid limit");
        var cases = db.query(caseCursor == null ? CASES.first() : CASES.after(),
            parameters(CASES, workspace, limit, caseCursor), (rs, row) -> new CaseSummary(
                rs.getObject("id", UUID.class), rs.getObject("provider", UUID.class), rs.getString("scope"),
                rs.getString("category"), rs.getString("object_id"), rs.getString("field"),
                rs.getObject("window_date", LocalDate.class), rs.getTimestamp("created_at").toInstant(),
                InvestigationState.valueOf(rs.getString("state")), rs.getString("owner"), rs.getInt("version")));
        var pending = db.query(pendingCursor == null ? PENDING.first() : PENDING.after(),
            parameters(PENDING, workspace, limit, pendingCursor), (rs, row) -> new Pending(
                rs.getObject("report_id", UUID.class), rs.getObject("provider", UUID.class),
                rs.getObject("business_date", LocalDate.class), rs.getString("provider_key")));

        String nextCase = null, nextPending = null;
        if (cases.size() > limit) {
            cases.removeLast();
            nextCase = cursor(cases.getLast().id(), null);
        }
        if (pending.size() > limit) {
            pending.removeLast();
            nextPending = cursor(pending.getLast().reportId(), pending.getLast().providerKey());
        }
        return new Page(cases, pending, nextCase, nextPending);
    }

    static String cursor(UUID id, String key) {
        String anchor = key == null ? id.toString() : id + "/" + key;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(anchor.getBytes(UTF_8));
    }

    // A cursor names a real row in this workspace. The server supplies its exact
    // PostgreSQL timestamp, so a client cannot truncate it or choose another scope.
    MapSqlParameterSource parameters(Listing listing, UUID workspace, int limit, String cursor) {
        var values = new MapSqlParameterSource("workspace", workspace).addValue("size", limit + 1);
        if (cursor == null) return values;
        try {
            if (cursor.length() > 512) throw new IllegalArgumentException();
            var parts = new String(Base64.getUrlDecoder().decode(cursor), UTF_8).split("/", 2);
            UUID id = UUID.fromString(parts[0]);
            String key = parts.length == 2 ? parts[1] : null;
            if ((listing == PENDING) != (key != null) || !cursor(id, key).equals(cursor)
                    || (key != null && key.indexOf(0) >= 0)) throw new IllegalArgumentException();
            values.addValue("id", id).addValue("key", key);
        } catch (IllegalArgumentException ex) {
            throw invalidCursor();
        }
        var at = db.queryForList(listing.anchor(), values, Timestamp.class).stream()
            .findFirst().orElseThrow(QueueReader::invalidCursor);
        return values.addValue("at", at);
    }

    private static ResponseStatusException invalidCursor() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid queue cursor");
    }
}
