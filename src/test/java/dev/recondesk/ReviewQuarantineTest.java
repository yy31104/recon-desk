package dev.recondesk;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.ObjectMapper;

class ReviewQuarantineTest extends HttpTest {
    @Container static final KafkaContainer kafka = new KafkaContainer("apache/kafka:4.4.0");
    private static final TopicPartition PARTITION = new TopicPartition(ReviewEvents.TOPIC, 0);

    private static ReviewEvents worker() {
        return new ReviewEvents(db, app.getBean(PlatformTransactionManager.class),
            app.getBean(ObjectMapper.class), kafka.getBootstrapServers());
    }

    private record Rejected(byte[] key, byte[] value, String reason) {}

    private static byte[] event(String id, int version, String state) {
        return json.createObjectNode().put("caseId", id).put("version", version)
            .put("state", state).toString().getBytes(UTF_8);
    }

    private static void committed(KafkaConsumer<byte[], byte[]> probe, long expected) {
        await().atMost(Duration.ofSeconds(45)).until(() -> {
            var offset = probe.committed(Set.of(PARTITION)).get(PARTITION);
            return offset != null && offset.offset() == expected;
        });
    }

    @Test
    void rejectedOffsetsSurviveDatabaseFailureReplayAndLaterMatchingEvidence() throws Exception {
        var report = json.readTree(send("/reports", fixture("provider_ahead")).body()).get("id").asString();
        String id = get("/cases").at("/cases/0/id").asString();
        String path = "/cases/" + id;
        var claim = json.createObjectNode().put("reportId", report).put("version", 0);
        assertThat(send(path + "/claim", claim.toString()).statusCode()).isEqualTo(200);
        byte[] key = id.getBytes(UTF_8);
        byte[] valid = event(id, 1, "CLAIMED");
        String foreign = UUID.randomUUID().toString();
        var rejected = List.of(
            new Rejected(key, null, "TOMBSTONE"),
            new Rejected(key, new byte[]{(byte) 0xc3, 0x28}, "INVALID_UTF8"),
            new Rejected(key, "{bad".getBytes(UTF_8), "INVALID_EVENT"),
            new Rejected(key, "null".getBytes(UTF_8), "INVALID_EVENT"),
            new Rejected(key, event(id, 1, "bad\0state"), "INVALID_EVENT"),
            new Rejected(key, (new String(valid, UTF_8) + " {}").getBytes(UTF_8), "INVALID_EVENT"),
            new Rejected(key, new String(valid, UTF_8).replace("{", "{\"version\":2,").getBytes(UTF_8), "INVALID_EVENT"),
            new Rejected(null, valid, "KEY_MISMATCH"),
            new Rejected(new byte[]{(byte) 0xff}, valid, "KEY_MISMATCH"),
            new Rejected(foreign.getBytes(UTF_8), event(foreign, 1, "CLAIMED"), "AUDIT_MISMATCH"),
            new Rejected(key, event(id, 1, "RESOLVED"), "AUDIT_MISMATCH"),
            new Rejected(key, event(id, 2, "ESCALATED"), "AUDIT_MISMATCH"));

        try (var sender = new KafkaProducer<>(Map.of("bootstrap.servers", kafka.getBootstrapServers()),
                new ByteArraySerializer(), new ByteArraySerializer())) {
            for (var bad : rejected) {
                sender.send(new ProducerRecord<>(ReviewEvents.TOPIC, 0, bad.key(), bad.value())).get();
            }
        }

        // The first quarantine write fails. The valid outbox event follows the bad records.
        db.execute("CREATE SEQUENCE quarantine_attempt");
        db.execute("ALTER TABLE review_event_quarantine ADD CONSTRAINT reject_once CHECK (nextval('quarantine_attempt')>1)");
        try (var probe = new KafkaConsumer<>(Map.of("bootstrap.servers", kafka.getBootstrapServers(),
                "group.id", ReviewEvents.GROUP, "enable.auto.commit", false),
                new ByteArrayDeserializer(), new ByteArrayDeserializer())) {
            probe.assign(List.of(PARTITION));
            int afterClaim = rejected.size() + 1;
            try (var events = worker()) {
                events.start();
                committed(probe, afterClaim);
            }
            assertThat(db.queryForObject("SELECT last_value FROM quarantine_attempt", Long.class))
                .isGreaterThan((long) rejected.size());
            assertThat(db.queryForList("SELECT reason FROM review_event_quarantine ORDER BY record_offset", String.class))
                .containsExactlyElementsOf(rejected.stream().map(Rejected::reason).toList());
            var projected = db.queryForMap("SELECT * FROM review_projection");
            assertThat(projected).containsEntry("version", 1).containsEntry("state", "CLAIMED");
            db.update("UPDATE review_event_quarantine SET acknowledged_at=clock_timestamp()");
            String snapshot = "SELECT * FROM review_event_quarantine ORDER BY record_offset";
            var original = db.queryForList(snapshot);
            assertThat(original.getFirst()).containsOnlyKeys("topic", "partition_id", "record_offset", "reason",
                "quarantined_at", "acknowledged_at");

            // The once-premature v2 now matches the audit. Only a new delivery may project it.
            var decision = claim.put("version", 1).put("decision", "ESCALATED").put("reason", "Missing journal");
            assertThat(send(path + "/decisions", decision.toString()).statusCode()).isEqualTo(200);
            db.update("UPDATE review_outbox SET next_attempt_at=now()+interval '1 hour' WHERE version=2");
            probe.commitSync(Map.of(PARTITION, new OffsetAndMetadata(0)));
            committed(probe, 0);
            try (var events = worker()) {
                events.start();
                committed(probe, afterClaim);
                assertThat(db.queryForList(snapshot)).isEqualTo(original);
                assertThat(db.queryForMap("SELECT * FROM review_projection")).isEqualTo(projected);
                db.update("UPDATE review_outbox SET next_attempt_at=now() WHERE version=2");
                committed(probe, afterClaim + 1);
                assertThat(db.queryForMap("SELECT * FROM review_projection"))
                    .containsEntry("version", 2).containsEntry("state", "ESCALATED");
                assertThat(count("case_events")).isEqualTo(2);
                System.out.printf("Quarantine: %d unique rejections, replay unchanged, offset %d, ESCALATED v2%n",
                    rejected.size(), afterClaim + 1);
            }
        } finally {
            db.execute("ALTER TABLE review_event_quarantine DROP CONSTRAINT reject_once");
            db.execute("DROP SEQUENCE quarantine_attempt");
        }
    }
}
