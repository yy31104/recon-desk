package dev.recondesk;

import static dev.recondesk.QueueTest.WORKSPACE;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/** Explicit -Dtest=QueueBenchmark only. All data lives in HttpTest's disposable container. */
class QueueBenchmark extends HttpTest {
    private static final int DEPTH = 94_975, LIMIT = 25, SAMPLES = 31;
    private NamedParameterJdbcTemplate sql;
    private QueueReader reader;

    @Test
    void compareEquivalentPages() throws Exception {
        QueueTest.seed(100_000);
        sql = new NamedParameterJdbcTemplate(db);
        reader = app.getBean(QueueReader.class);
        for (String table : List.of("reports", "investigations", "pending_settlements", "pending_queue")) {
            assertThat(count(table)).isEqualTo(120_000);
            db.execute("ANALYZE " + table);
        }
        System.out.println("BEGIN QUEUE EVIDENCE");
        System.out.println("PostgreSQL " + db.queryForObject("SHOW server_version", String.class));
        System.out.println("120000 rows per table, 100000 per primary queue, depth " + DEPTH);
        String caseCursor = measure(QueueReader.CASES, "investigations_workspace_queue");
        String pendingCursor = measure(QueueReader.PENDING, "pending_workspace_queue");
        httpPage("first", "/cases");
        httpPage("deep", "/cases?caseCursor=" + caseCursor + "&pendingCursor=" + pendingCursor);
        System.out.println("END QUEUE EVIDENCE");
    }

    private void httpPage(String name, String path) throws Exception {
        long[] times = new long[SAMPLES];
        int bytes = 0;
        for (int i = -5; i < SAMPLES; i++) {
            long start = System.nanoTime();
            var response = send(path, null);
            long elapsed = System.nanoTime() - start;
            if (i >= 0) times[i] = elapsed;
            assertThat(response.statusCode()).isEqualTo(200);
            var page = json.readTree(response.body());
            assertThat(page.get("cases").size()).isEqualTo(LIMIT);
            assertThat(page.get("pending").size()).isEqualTo(LIMIT);
            assertThat(page.has("nextCaseCursor") && page.has("nextPendingCursor")).isTrue();
            bytes = response.body().getBytes(StandardCharsets.UTF_8).length;
        }
        report("HTTP " + name + " page 200, 25 cases + 25 pending, " + bytes + " bytes", times);
    }

    private String measure(QueueReader.Listing listing, String index) {
        var start = reader.parameters(listing, WORKSPACE, LIMIT, null);
        String offset = listing.first() + " OFFSET " + DEPTH;
        var anchor = sql.queryForList(listing.first() + " OFFSET " + (DEPTH - 1), start).getFirst();
        String token = listing == QueueReader.CASES
            ? QueueReader.cursor((UUID) anchor.get("id"), null)
            : QueueReader.cursor((UUID) anchor.get("report_id"), (String) anchor.get("provider_key"));
        var deep = reader.parameters(listing, WORKSPACE, LIMIT, token);
        var expected = sql.queryForList(offset, start);
        assertThat(expected).hasSize(LIMIT + 1);
        System.out.println("Index " + index);
        explain("first", listing.first(), start, index);
        explain("offset", offset, start, null);
        explain("anchor", listing.anchor(), deep, null);
        explain("seek", listing.after(), deep, index);

        long[] baseline = new long[SAMPLES], seek = new long[SAMPLES];
        for (int i = -5; i < SAMPLES; i++) {
            for (int j = 0; j < 2; j++) {
                boolean keyset = (i + j) % 2 == 0;
                long before = System.nanoTime();
                List<Map<String, Object>> rows = keyset
                    ? sql.queryForList(listing.after(), reader.parameters(listing, WORKSPACE, LIMIT, token))
                    : sql.queryForList(offset, start);
                long elapsed = System.nanoTime() - before;
                assertThat(rows).containsExactlyElementsOf(expected);
                if (i >= 0) (keyset ? seek : baseline)[i] = elapsed;
            }
        }
        report("offset", baseline);
        report("seek with anchor", seek);
        return token;
    }

    private void report(String label, long[] samples) {
        Arrays.sort(samples);
        System.out.printf(Locale.ROOT, "%s n=%d p50=%.3f ms p95=%.3f ms%n",
            label, SAMPLES, samples[SAMPLES / 2] / 1e6, samples[(int) Math.ceil(0.95 * SAMPLES) - 1] / 1e6);
    }

    private void explain(String page, String query, MapSqlParameterSource params, String index) {
        var plan = String.join("\n", sql.queryForList(
            "EXPLAIN (ANALYZE, BUFFERS, TIMING OFF) " + query, params, String.class));
        System.out.println(page + "\n" + plan);
        if (index != null) assertThat(plan).contains(index).doesNotContain("Seq Scan");
    }
}
