package dev.recondesk;

import static dev.recondesk.QueueTest.WORKSPACE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Explicit -Dtest=SessionBenchmark only. The HTTP server and PostgreSQL are disposable. */
class SessionBenchmark extends HttpTest {
    private static final int READERS = 8, ROUNDS = 25, SIZE = 25, DEPTH = 94_975;
    private final CyclicBarrier round = new CyclicBarrier(READERS + 1);
    private final List<Timing> timings = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger failures = new AtomicInteger();

    private record Timing(String name, long start, long finish) {}
    private record Session(HttpClient http, JsonNode csrf) {}
    private record Page(List<String> cases, List<String> pending) {
        Page slice(int start, int pendingStart) {
            return new Page(cases.subList(start, start + SIZE), pending.subList(pendingStart, pendingStart + SIZE));
        }

        Page afterImports(int completed) {
            // Alternating case and pending imports prepend a known prefix to the final SQL order.
            return slice((ROUNDS + 1) / 2 - (completed + 1) / 2, ROUNDS / 2 - completed / 2);
        }

        static Page read(JsonNode body) {
            return new Page(body.get("cases").values().stream().map(n -> n.get("id").asString()).toList(),
                body.get("pending").values().stream()
                    .map(n -> n.get("reportId").asString() + "/" + n.get("providerKey").asString()).toList());
        }
    }

    private static Page expected(int offset, int rows) {
        return new Page(db.queryForList("""
            SELECT id::text FROM investigations WHERE workspace=?
            ORDER BY created_at DESC, id LIMIT ? OFFSET ?
            """, String.class, WORKSPACE, rows, offset), db.queryForList("""
            SELECT report_id || '/' || provider_key FROM pending_settlements p JOIN reports r ON p.report_id=r.id
            WHERE workspace=? ORDER BY imported_at DESC, report_id, provider_key LIMIT ? OFFSET ?
            """, String.class, WORKSPACE, rows, offset));
    }

    private static HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(15));
    }

    private static JsonNode fetch(HttpClient http, String path) throws Exception {
        var result = http.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(result.statusCode()).isEqualTo(200);
        return json.readTree(result.body());
    }

    private static Session login(String username, Set<String> ids) throws Exception {
        var cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        var http = HttpClient.newBuilder().cookieHandler(cookies).build();
        var csrf = fetch(http, "/csrf");
        var login = request("/login").header("Origin", base)
            .header(csrf.get("headerName").asString(), csrf.get("token").asString())
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString("username=" + username + "&password=" + PASSWORD)).build();
        assertThat(http.send(login, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(204);
        assertThat(fetch(http, "/me").get("username").asString()).isEqualTo(username);
        ids.add(cookies.getCookieStore().getCookies().stream().filter(c -> c.getName().equals("JSESSIONID"))
            .findFirst().orElseThrow().getValue());
        return new Session(http, fetch(http, "/csrf"));
    }

    private JsonNode timed(Session session, String name, HttpRequest request, int status) throws Exception {
        long start = System.nanoTime();
        try {
            var result = session.http().send(request, HttpResponse.BodyHandlers.ofString());
            long finish = System.nanoTime();
            if (result.statusCode() != status) throw new IllegalStateException(name + " HTTP " + result.statusCode());
            JsonNode body = json.readTree(result.body());
            timings.add(new Timing(name, start, finish));
            return body;
        } catch (Exception ex) {
            failures.incrementAndGet();
            throw ex;
        }
    }

    private List<Page> browse(Session viewer, String cursor) throws Exception {
        var pages = new ArrayList<Page>();
        for (int i = 0; i < ROUNDS; i++) {
            round.await(30, TimeUnit.SECONDS);
            for (int pair = 0; pair < 2; pair++) {
                pages.add(Page.read(timed(viewer, "first", request("/cases").GET().build(), 200)));
                var deep = timed(viewer, "deep", request(cursor).GET().build(), 200);
                pages.add(Page.read(deep));
                cursor = "/cases?caseCursor=" + deep.get("nextCaseCursor").asString()
                    + "&pendingCursor=" + deep.get("nextPendingCursor").asString();
            }
        }
        return pages;
    }

    private void write(Session reviewer) throws Exception {
        String[] source = {fixture("provider_ahead"), fixture("unassigned")};
        for (int i = 0; i < ROUNDS; i++) {
            String id = UUID.nameUUIDFromBytes(("session-import-" + i).getBytes(UTF_8)).toString();
            String body = source[i % 2].replace("40000000-0000-4000-8000-000000000003", id);
            var post = request("/reports").header("Origin", base).header("Content-Type", "application/json")
                .header(reviewer.csrf().get("headerName").asString(), reviewer.csrf().get("token").asString())
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            round.await(30, TimeUnit.SECONDS);
            var receipt = timed(reviewer, "import", post, 201);
            assertThat(receipt.get("observations").asInt()).isEqualTo(1 - i % 2);
            assertThat(receipt.get("pending").asInt()).isEqualTo(i % 2);
        }
    }

    private static int checkOrder(List<Page> pages, Page first, Page deep) {
        int errors = 0;
        for (int i = 0; i < ROUNDS; i++) {
            var before = first.afterImports(i);
            var after = first.afterImports(i + 1);
            // A read may see either snapshot of the one concurrent import, never a reversal.
            for (int pair = 0; pair < 2; pair++) {
                int index = i * 4 + 2 * pair;
                var head = pages.get(index);
                if (head.equals(after)) before = after;
                else if (!head.equals(before)) errors++;
                int start = 1 + (2 * i + pair) * SIZE;
                if (!pages.get(index + 1).equals(deep.slice(start, start))) errors++;
            }
        }
        return errors;
    }

    @Test
    void readWhileImporting() throws Exception {
        QueueTest.seed(100_000);
        for (String table : List.of("reports", "investigations", "pending_settlements", "pending_queue")) {
            assertThat(count(table)).isEqualTo(120_000);
            db.execute("ANALYZE " + table);
        }
        var deep = expected(DEPTH - 1, 1 + 2 * ROUNDS * SIZE);
        var key = deep.pending().getFirst().split("/", 2);
        String cursor = "/cases?caseCursor=" + QueueReader.cursor(UUID.fromString(deep.cases().getFirst()), null)
            + "&pendingCursor=" + QueueReader.cursor(UUID.fromString(key[0]), key[1]);
        var ids = new HashSet<String>();
        var sessions = new ArrayList<Session>();
        var reads = new ArrayList<Future<List<Page>>>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < READERS; i++) {
                var viewer = login("viewer", ids);
                sessions.add(viewer);
                fetch(viewer.http(), "/cases");
                fetch(viewer.http(), cursor);
            }
            var reviewer = login("reviewer-alex", ids);
            sessions.add(reviewer);
            assertThat(ids.size()).isEqualTo(READERS + 1);
            for (var viewer : sessions.subList(0, READERS)) reads.add(pool.submit(() -> browse(viewer, cursor)));
            write(reviewer);
            for (var result : reads) assertThat(result.get()).hasSize(ROUNDS * 4);
        } finally {
            sessions.forEach(s -> s.http().close());
        }
        var first = expected(0, SIZE + ROUNDS);
        int orderErrors = 0;
        for (var result : reads) orderErrors += checkOrder(result.get(), first, deep);
        long overlap = timings.stream().filter(t -> t.name().equals("import"))
            .filter(w -> timings.stream().anyMatch(r -> !r.name().equals("import")
                && r.start() < w.finish() && w.start() < r.finish())).count();
        System.out.println("BEGIN SESSION EVIDENCE");
        System.out.println("PostgreSQL " + db.queryForObject("SHOW server_version", String.class));
        System.out.printf("Sessions=%d readers=%d writer=1 rounds=%d depth=%d HTTP/errors=%d page mismatches=%d%n",
            ids.size(), READERS, ROUNDS, DEPTH, failures.get(), orderErrors);
        System.out.printf("Imports overlapping at least one read=%d/%d%n", overlap, ROUNDS);
        for (String name : List.of("first", "deep", "import")) {
            long[] times = timings.stream().filter(t -> t.name().equals(name))
                .mapToLong(t -> t.finish() - t.start()).sorted().toArray();
            System.out.printf(Locale.ROOT, "%s n=%d p50=%.3f ms p95=%.3f ms p99=%.3f ms%n",
                name, times.length, percentile(times, 50), percentile(times, 95), percentile(times, 99));
        }
        System.out.println("END SESSION EVIDENCE");
        assertThat(timings).hasSize(READERS * ROUNDS * 4 + ROUNDS);
        assertThat(overlap).isPositive();
        assertThat(orderErrors + failures.get()).isZero();
        assertThat(count("investigations")).isEqualTo(120_000 + (ROUNDS + 1) / 2);
        assertThat(count("pending_queue")).isEqualTo(120_000 + ROUNDS / 2);
    }

    private static double percentile(long[] sorted, int percentile) {
        return sorted[(int) Math.ceil(percentile * sorted.length / 100.0) - 1] / 1e6;
    }
}
