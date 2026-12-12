package dev.recondesk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.ObjectMapper;

class ReviewEventsTest extends HttpTest {
    @Container static final KafkaContainer kafka = new KafkaContainer("apache/kafka:4.4.0");
    private static final TopicPartition PARTITION = new TopicPartition(ReviewEvents.TOPIC, 0);

    private static ReviewEvents events(String servers) {
        return new ReviewEvents(db, app.getBean(PlatformTransactionManager.class),
            app.getBean(ObjectMapper.class), servers);
    }

    private static String openCase() throws Exception {
        assertThat(send("/reports", fixture("provider_ahead")).statusCode()).isEqualTo(201);
        return "/cases/" + get("/cases").at("/cases/0/id").asString();
    }

    private static String request(String path, int version) throws Exception {
        var data = json.createObjectNode().put("reportId", get(path).at("/observations/0/reportId").asString())
            .put("version", version);
        if (version == 1) data.put("decision", "ESCALATED").put("reason", "Missing journal entry");
        return data.toString();
    }

    @Test
    void enqueueFailureRollsBackClaimAndAudit() throws Exception {
        var path = openCase();
        db.execute("ALTER TABLE review_outbox ADD CONSTRAINT force_enqueue_failure CHECK (false) NOT VALID");
        try {
            assertThat(send(path + "/claim", request(path, 0)).statusCode()).isEqualTo(500);
        } finally {
            db.execute("ALTER TABLE review_outbox DROP CONSTRAINT force_enqueue_failure");
        }
        assertThat(get(path).at("/investigation/state").asString()).isEqualTo("OPEN");
        assertThat(count("case_events")).isZero();
        assertThat(count("review_outbox")).isZero();
    }

    @Test
    void brokerFailureConcurrentWorkersAndAckReplay() throws Exception {
        assertThat(app.getBeansOfType(ReviewEvents.class)).isEmpty();
        var path = openCase();
        assertThat(send(path + "/claim", request(path, 0)).statusCode()).isEqualTo(200);
        assertThat(send(path + "/claim", request(path, 0)).statusCode()).isEqualTo(409);
        assertThat(send(path + "/decisions", request(path, 1)).statusCode()).isEqualTo(200);
        assertThat(count("review_outbox")).isEqualTo(2);

        try (var offline = events("127.0.0.1:1"); var sender = offline.producer()) {
            assertThat(offline.publishOne(sender)).isFalse();
        }
        assertThat(count("review_outbox WHERE version=1 AND attempts=1 AND next_attempt_at>created_at")).isOne();
        assertThat(count("review_outbox WHERE published_at IS NULL")).isEqualTo(2);

        var address = kafka.getBootstrapServers();
        try (var worker = events(address); var sender = worker.producer();
             var probe = new KafkaConsumer<>(Map.of("bootstrap.servers", address, "group.id", ReviewEvents.GROUP,
                 "enable.auto.commit", false), new StringDeserializer(), new StringDeserializer())) {
            // Hold v1 in a separate connection. SKIP LOCKED must not let v2 overtake v1.
            db.update("UPDATE review_outbox SET next_attempt_at=now()");
            try (var lock = db.getDataSource().getConnection(); var statement = lock.createStatement()) {
                lock.setAutoCommit(false);
                statement.execute("SELECT FROM review_outbox WHERE version=1 FOR UPDATE");
                assertThat(CompletableFuture.supplyAsync(() -> worker.publishOne(sender))
                    .get(5, TimeUnit.SECONDS)).isFalse();
                lock.rollback();
            }

            // Force a real DB error after Kafka has acknowledged v1, before the mark can commit.
            db.execute("ALTER TABLE review_outbox ADD CONSTRAINT force_ack_loss CHECK (published_at IS NULL)");
            try {
                assertThatThrownBy(() -> worker.publishOne(sender)).hasMessageContaining("force_ack_loss");
            } finally {
                db.execute("ALTER TABLE review_outbox DROP CONSTRAINT force_ack_loss");
            }
            assertThat(count("review_outbox WHERE published_at IS NULL")).isEqualTo(2);
            probe.assign(List.of(PARTITION));
            probe.seekToBeginning(List.of(PARTITION));
            var observed = new ArrayList<Integer>();
            String id = path.substring("/cases/".length());
            // A sequence survives rollback. Reject the first projection of v2 only.
            db.execute("CREATE SEQUENCE projection_attempt");
            db.execute("""
                ALTER TABLE review_projection ADD CONSTRAINT reject_first_projection
                CHECK (CASE WHEN version=2 THEN nextval('projection_attempt')>1 ELSE true END)
                """);
            try {
                worker.start();
                readUntil(probe, id, observed, 3);
                assertThat(db.queryForObject("SELECT last_value FROM projection_attempt", Long.class))
                    .isGreaterThanOrEqualTo(2);
            } finally {
                db.execute("ALTER TABLE review_projection DROP CONSTRAINT reject_first_projection");
                db.execute("DROP SEQUENCE projection_attempt");
            }
            assertThat(observed).containsExactly(1, 1, 2);
            assertThat(count("review_outbox WHERE published_at IS NOT NULL")).isEqualTo(2);
            var before = db.queryForMap("SELECT * FROM review_projection");
            assertThat(before).containsEntry("version", 2).containsEntry("state", "ESCALATED");

            db.update("UPDATE review_outbox SET published_at=NULL WHERE version=1");
            readUntil(probe, id, observed, 4);
            assertThat(observed).containsExactly(1, 1, 2, 1);
            assertThat(db.queryForMap("SELECT * FROM review_projection")).isEqualTo(before);
            assertThat(count("case_events")).isEqualTo(2);
            System.out.printf("Kafka versions %s, committed offset 4, one unchanged v2 projection, two audit rows%n", observed);
        }
    }

    private static void readUntil(KafkaConsumer<String, String> probe, String id, List<Integer> versions, int offset) {
        await().atMost(Duration.ofSeconds(30)).until(() -> {
            for (var record : probe.poll(Duration.ofMillis(200))) {
                assertThat(record.key()).isEqualTo(id);
                var payload = json.readTree(record.value());
                assertThat(payload.get("caseId").asString()).isEqualTo(id);
                assertThat(payload.size()).isEqualTo(3);
                versions.add(payload.get("version").asInt());
            }
            var committed = probe.committed(Set.of(PARTITION)).get(PARTITION);
            return versions.size() >= offset && committed != null && committed.offset() >= offset;
        });
    }
}
