package dev.recondesk;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;

class MonitoringTest extends HttpTest {
    private static final String SCRAPE = "/actuator/prometheus";

    @Test
    void normalDemoDoesNotPublishActuator() throws Exception {
        assertThat(app.getBeansOfType(ReviewMetrics.class)).isEmpty();
        assertThat(send(SCRAPE, null).statusCode()).isEqualTo(404);
        assertThat(send("/actuator/health", null).statusCode()).isEqualTo(404);
    }

    @Test
    void separateScrapeReportsBacklogRetryAndProjectionProgress() throws Exception {
        String password = UUID.randomUUID().toString();
        try (var monitored = new SpringApplicationBuilder(ReconDeskApplication.class)
                .profiles("monitoring").run("--server.port=0", "--management.server.port=0",
                    "--ALEX_PASSWORD=" + password, "--SAM_PASSWORD=" + password,
                    "--VIEWER_PASSWORD=" + password, "--OTHER_PASSWORD=" + password,
                    "--spring.datasource.url=" + postgres.getJdbcUrl(),
                    "--spring.datasource.username=" + postgres.getUsername(),
                    "--spring.datasource.password=" + postgres.getPassword())) {
            int port = ((WebServerApplicationContext) monitored).getWebServer().getPort();
            int metrics = monitored.getEnvironment().getRequiredProperty("local.management.port", Integer.class);
            assertThat(metrics).isNotEqualTo(port);
            assertThat(read(port, SCRAPE).statusCode()).isEqualTo(401);
            assertThat(read(port, "/me").statusCode()).isEqualTo(401);
            assertThat(read(metrics, "/cases").statusCode()).isIn(403, 404);
            assertThat(read(metrics, "/actuator/health").statusCode()).isIn(403, 404);

            var report = json.readTree(send("/reports", fixture("provider_ahead")).body());
            var id = get("/cases").at("/cases/0/id").asString();
            String body = json.createObjectNode().put("reportId", report.get("id").asString())
                .put("version", 0).toString();
            assertThat(send("/cases/" + id + "/claim", body).statusCode()).isEqualTo(200);
            var sampler = monitored.getBean(ReviewMetrics.class);
            db.update("UPDATE review_outbox SET attempts = 1, created_at = now() - interval '90 seconds'");
            sampler.sample();
            var scrape = read(metrics, SCRAPE);
            assertThat(scrape.statusCode()).isEqualTo(200);
            assertThat(scrape.body()).contains("recon_outbox_pending 1.0", "recon_outbox_retrying 1.0",
                "recon_sample_up 1.0", "recon_events_enabled 0.0", "recon_consumer_unprojected 0.0",
                "http_server_requests_seconds_bucket", "hikaricp_connections_pending")
                .doesNotContain(id, "reviewer-alex", report.get("id").asString());

            db.update("UPDATE review_outbox SET published_at = now()");
            sampler.sample();
            assertThat(read(metrics, SCRAPE).body()).contains("recon_outbox_pending 0.0",
                "recon_outbox_oldest_seconds 0.0", "recon_outbox_retrying 0.0", "recon_consumer_unprojected 1.0");
            db.update("INSERT INTO review_projection(case_id,version,state) SELECT case_id,version,state FROM case_events");
            sampler.sample();
            assertThat(read(metrics, SCRAPE).body()).contains("recon_consumer_unprojected 0.0",
                "recon_consumer_quarantine_open 0.0");
            db.update("""
                INSERT INTO review_event_quarantine(topic, partition_id, record_offset, reason)
                VALUES ('recon.review.v1',0,10,'TOMBSTONE'), ('recon.review.v1',0,11,'KEY_MISMATCH')
                """);
            sampler.sample();
            assertThat(read(metrics, SCRAPE).body()).contains("recon_consumer_quarantine_open 1.0")
                .doesNotContain("TOMBSTONE", "KEY_MISMATCH", "recon.review.v1", "record_offset");
            db.update("UPDATE review_event_quarantine SET acknowledged_at=now()");
            sampler.sample();
            assertThat(read(metrics, SCRAPE).body()).contains("recon_consumer_quarantine_open 0.0");
        }
    }

    private HttpResponse<String> read(int port, String path) throws Exception {
        var uri = URI.create("http://127.0.0.1:" + port + path);
        return client.send(HttpRequest.newBuilder(uri).timeout(java.time.Duration.ofSeconds(5)).build(),
            HttpResponse.BodyHandlers.ofString());
    }
}
