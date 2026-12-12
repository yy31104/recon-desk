package dev.recondesk;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.node.ObjectNode;

class EvidenceDecisionTest extends HttpTest {
    private record Review(String path, ObjectNode body) {}

    private Review claim() throws Exception {
        var receipt = send("/reports", fixture("provider_ahead"));
        assertThat(receipt.statusCode()).isEqualTo(201);
        var path = "/cases/" + get("/cases").at("/cases/0/id").asString();
        var body = json.createObjectNode().put("reportId", json.readTree(receipt.body()).get("id").asString())
            .put("ordinal", 0).put("version", 0);
        assertThat(send(path + "/claim", body.toString()).statusCode()).isEqualTo(200);
        return new Review(path, body.put("version", 1).put("reason", "Missing journal entry").put("decision", "ESCALATED"));
    }

    private String later() throws Exception {
        var report = json.readTree(fixture("provider_ahead")).asObject().put("statement_version", 2);
        report.get("inputs").asObject().put("statement_version", 2);
        report.at("/issues/0").asObject().put("expected", 3);
        return report.toString();
    }

    @Test
    void replaysAndLateImportsPreserveTheRecordedSnapshot() throws Exception {
        var review = claim();
        var decide = review.path + "/decisions";
        assertThat(send("/reports", fixture("provider_ahead")).statusCode()).isEqualTo(200);
        assertThat(get(review.path).get("evidenceRevision").asLong()).isOne();
        assertThat(send(decide, review.body.put("evidenceRevision", 0).toString()).statusCode()).isEqualTo(400);
        assertThat(send(decide, review.body.put("evidenceRevision", 2).toString()).statusCode()).isEqualTo(409);
        assertThat(send(decide, review.body.put("evidenceRevision", 1).toString()).statusCode()).isEqualTo(200);
        var history = get(review.path + "/history");
        assertThat(send("/reports", later()).statusCode()).isEqualTo(201);
        assertThat(get(review.path).get("evidenceRevision").asLong()).isEqualTo(2);
        assertThat(history.at("/1/evidenceRevision").asLong()).isOne();
        assertThat(get(review.path + "/history")).isEqualTo(history);
        assertThat(count("review_outbox")).isEqualTo(2);
    }

    @Test
    void decisionWaitingBehindAnImportRechecksTheCommittedEvidenceBeforeWriting() throws Exception {
        var review = claim();
        var decide = review.path + "/decisions";
        var stale = review.body.deepCopy().put("evidenceRevision", 1).toString();
        var bytes = later().getBytes(StandardCharsets.UTF_8);
        var transaction = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
        try (var pool = Executors.newSingleThreadExecutor()) {
            var pending = transaction.execute(status -> {
                app.getBean(ReportImporter.class).store(MatchReport.parse(bytes), bytes);
                var result = pool.submit(() -> send(decide, stale));
                // Observe a real waiter on this transaction before allowing the import to commit.
                long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                while (System.nanoTime() < until && !result.isDone()) {
                    db.execute("SELECT pg_stat_clear_snapshot()");
                    if (db.queryForObject("""
                        SELECT EXISTS (SELECT FROM pg_stat_activity
                          WHERE pg_backend_pid() = ANY(pg_blocking_pids(pid)))
                        """, Boolean.class)) return result;
                    java.util.concurrent.locks.LockSupport.parkNanos(20_000_000);
                }
                throw new AssertionError("Decision did not wait for the import");
            });
            assertThat(pending.get(15, TimeUnit.SECONDS).statusCode()).isEqualTo(409);
        }
        assertThat(send(decide, review.body.toString()).statusCode()).isEqualTo(409);
        var after = get(review.path);
        assertThat(after.at("/investigation/state").asString()).isEqualTo("CLAIMED");
        assertThat(after.at("/investigation/version").asInt()).isOne();
        assertThat(after.get("evidenceRevision").asLong()).isEqualTo(2);
        assertThat(count("case_events")).isOne();
        assertThat(count("review_outbox")).isOne();
        assertThat(send(decide, review.body.put("evidenceRevision", 2).toString()).statusCode()).isEqualTo(200);
        var events = get(review.path + "/history");
        assertThat(events.at("/0/evidenceRevision").asLong()).isOne();
        assertThat(events.at("/1/evidenceRevision").asLong()).isEqualTo(2);
        assertThat(events.at("/1/reportId")).isEqualTo(review.body.get("reportId"));
        assertThat(count("review_outbox")).isEqualTo(2);
    }
}
