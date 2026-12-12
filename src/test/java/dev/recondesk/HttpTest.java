package dev.recondesk;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers
abstract class HttpTest {
    @Container static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18");
    static final HttpClient client = HttpClient.newHttpClient();
    static final JsonMapper json = JsonMapper.builder().build();
    private static final String PASSWORD = UUID.randomUUID().toString();
    static ConfigurableApplicationContext app;
    static String base;
    static JdbcTemplate db;

    @BeforeAll
    static void start() {
        app = new SpringApplicationBuilder(ReconDeskApplication.class).run(
            "--ALEX_PASSWORD=" + PASSWORD, "--SAM_PASSWORD=" + PASSWORD,
            "--VIEWER_PASSWORD=" + PASSWORD, "--OTHER_PASSWORD=" + PASSWORD,
            "--server.port=0", "--spring.datasource.url=" + postgres.getJdbcUrl(),
            "--spring.datasource.username=" + postgres.getUsername(),
            "--spring.datasource.password=" + postgres.getPassword());
        base = "http://127.0.0.1:" + ((WebServerApplicationContext) app).getWebServer().getPort();
        db = app.getBean(JdbcTemplate.class);
    }

    @AfterAll
    static void stop() {
        if (app != null) app.close();
    }

    @BeforeEach
    void reset() {
        db.execute("TRUNCATE reports, investigations CASCADE");
    }

    static String fixture(String scenario) throws Exception {
        return Files.readString(Path.of("fixtures/ledgerops", scenario + ".json"));
    }

    static HttpResponse<String> send(String path, String body) throws Exception {
        return sendAs("reviewer-alex", path, body);
    }

    static HttpResponse<String> sendAs(String username, String path, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(java.time.Duration.ofSeconds(15));
        if (username != null) {
            var credentials = (username + ":" + PASSWORD).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            request.header("Authorization", "Basic " + Base64.getEncoder().encodeToString(credentials));
        }
        if (body != null) request.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    static JsonNode get(String path) throws Exception {
        var response = send(path, null);
        org.assertj.core.api.Assertions.assertThat(response.statusCode()).as(path).isEqualTo(200);
        return json.readTree(response.body());
    }

    static int count(String table) {
        return db.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    static <T> List<T> race(Callable<T> a, Callable<T> b) throws Exception {
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> { gate.await(10, TimeUnit.SECONDS); return a.call(); });
            var second = pool.submit(() -> { gate.await(10, TimeUnit.SECONDS); return b.call(); });
            return List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
        }
    }
}
