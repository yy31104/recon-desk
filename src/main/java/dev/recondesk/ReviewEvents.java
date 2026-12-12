package dev.recondesk;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

@Component
@ConditionalOnProperty(name = "recon.events.enabled", havingValue = "true")
class ReviewEvents implements AutoCloseable {
    static final String TOPIC = "recon.review.v1";
    static final String GROUP = "recon.review-projection.v1";
    private static final JsonMapper EVENT_JSON = JsonMapper.builder()
        .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build();
    private static final Set<String> STATES = Set.of("CLAIMED", "ESCALATED", "RESOLVED");
    private static final Logger log = LoggerFactory.getLogger(ReviewEvents.class);
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final ObjectMapper json;
    private final String servers;

    record Change(UUID caseId, int version, String state) {}

    ReviewEvents(JdbcTemplate db, PlatformTransactionManager manager, ObjectMapper json,
                 @Value("${recon.kafka.bootstrap.servers:kafka:9092}") String servers) {
        this.db = db;
        this.transaction = new TransactionTemplate(manager);
        this.json = json;
        this.servers = servers;
    }

    @PostConstruct
    void start() {
        workers.submit(() -> supervise("publisher", this::publish));
        workers.submit(() -> supervise("projection", this::consume));
    }

    private void supervise(String name, Runnable work) {
        while (!workers.isShutdown()) {
            try {
                work.run();
            } catch (RuntimeException ex) {
                if (workers.isShutdown()) return;
                log.warn("Review {} restarting after {}", name, ex.getClass().getSimpleName());
                pause(2000);
            }
        }
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    KafkaProducer<String, String> producer() {
        return new KafkaProducer<>(Map.of("bootstrap.servers", servers, "acks", "all",
            "enable.idempotence", true, "max.block.ms", 2000, "request.timeout.ms", 2000,
            "delivery.timeout.ms", 5000), new StringSerializer(), new StringSerializer());
    }

    private void publish() {
        try (var producer = producer()) {
            while (!workers.isShutdown()) {
                if (!publishOne(producer)) pause(300);
            }
        }
    }

    // Lock one outbox row only. A second worker may serve another case, never its successor.
    boolean publishOne(KafkaProducer<String, String> producer) {
        return transaction.execute(status -> {
            var ready = db.query("""
                SELECT o.case_id, o.version, e.state
                FROM review_outbox o JOIN case_events e USING (case_id, version)
                WHERE o.published_at IS NULL AND o.next_attempt_at <= now()
                  AND NOT EXISTS (
                    SELECT FROM review_outbox p WHERE p.case_id=o.case_id
                      AND p.version<o.version AND p.published_at IS NULL)
                ORDER BY o.next_attempt_at, o.case_id, o.version
                LIMIT 1 FOR UPDATE OF o SKIP LOCKED
                """, (rs, i) -> new Change(rs.getObject(1, UUID.class), rs.getInt(2), rs.getString(3)));
            if (ready.isEmpty()) return false;
            var event = ready.getFirst();
            try {
                producer.send(new ProducerRecord<>(TOPIC, event.caseId().toString(),
                    json.writeValueAsString(event))).get();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Publisher stopped", ex);
            } catch (ExecutionException | KafkaException ex) {
                db.update("""
                    UPDATE review_outbox SET attempts=attempts+1,
                      next_attempt_at=clock_timestamp()+interval '1 second'*(1 << least(attempts,6))
                    WHERE case_id=? AND version=?
                    """, event.caseId(), event.version());
                log.warn("Review publication deferred after {}", ex.getClass().getSimpleName());
                return false;
            }
            db.update("UPDATE review_outbox SET published_at=clock_timestamp() WHERE case_id=? AND version=?",
                event.caseId(), event.version());
            return true;
        });
    }

    private void consume() {
        try (var consumer = new KafkaConsumer<>(Map.of("bootstrap.servers", servers, "group.id", GROUP,
                "enable.auto.commit", false, "auto.offset.reset", "earliest", "default.api.timeout.ms", 10000,
                "request.timeout.ms", 5000), new ByteArrayDeserializer(), new ByteArrayDeserializer())) {
            consumer.subscribe(List.of(TOPIC));
            while (!workers.isShutdown()) {
                var records = consumer.poll(Duration.ofMillis(500));
                if (records.isEmpty()) continue;
                for (var record : records) project(record);
                // Both projection and quarantine writes must finish before committing the batch.
                consumer.commitSync();
            }
        }
    }

    private static Change decode(byte[] bytes) throws CharacterCodingException {
        var text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes));
        var node = EVENT_JSON.readTree(text.toString());
        if (node == null || !node.isObject() || node.size() != 3 || !node.path("caseId").isString()
                || !node.path("version").isIntegralNumber() || !node.path("version").canConvertToInt()
                || !node.path("state").isString() || !STATES.contains(node.get("state").stringValue())) {
            throw new IllegalArgumentException("Invalid event shape");
        }
        String key = node.get("caseId").stringValue();
        UUID id = UUID.fromString(key);
        if (!id.toString().equals(key)) throw new IllegalArgumentException("Invalid UUID");
        return new Change(id, node.get("version").intValue(), node.get("state").stringValue());
    }

    private void project(ConsumerRecord<byte[], byte[]> record) {
        if (record.value() == null) {
            quarantine(record, "TOMBSTONE");
            return;
        }
        Change event;
        try {
            event = decode(record.value());
        } catch (CharacterCodingException ex) {
            quarantine(record, "INVALID_UTF8");
            return;
        } catch (JacksonException | IllegalArgumentException ex) {
            quarantine(record, "INVALID_EVENT");
            return;
        }
        if (!Arrays.equals(record.key(), event.caseId().toString().getBytes(StandardCharsets.UTF_8))) {
            quarantine(record, "KEY_MISMATCH");
            return;
        }
        // Distinguish stale deliveries from missing audit evidence. A previously rejected
        // offset stays rejected even if a matching review is committed after quarantine.
        boolean matches = db.queryForObject("""
            WITH evidence AS (
                SELECT case_id, version, state FROM case_events WHERE case_id=? AND version=? AND state=?
            ), applied AS (
                INSERT INTO review_projection(case_id, version, state)
                SELECT * FROM evidence WHERE NOT EXISTS (
                    SELECT FROM review_event_quarantine WHERE topic=? AND partition_id=? AND record_offset=?)
                ON CONFLICT (case_id) DO UPDATE SET version=excluded.version, state=excluded.state,
                    projected_at=clock_timestamp()
                WHERE review_projection.version < excluded.version
            )
            SELECT EXISTS (SELECT FROM evidence)
            """, Boolean.class, event.caseId(), event.version(), event.state(),
            record.topic(), record.partition(), record.offset());
        if (!matches) quarantine(record, "AUDIT_MISMATCH");
    }

    private void quarantine(ConsumerRecord<byte[], byte[]> record, String reason) {
        db.update("""
            INSERT INTO review_event_quarantine(topic, partition_id, record_offset, reason)
            VALUES (?, ?, ?, ?) ON CONFLICT (topic, partition_id, record_offset) DO NOTHING
            """, record.topic(), record.partition(), record.offset(), reason);
    }

    @Override
    @PreDestroy
    public void close() {
        // Let the current poll or bounded delivery finish before closing the clients.
        workers.shutdown();
        try {
            if (!workers.awaitTermination(8, TimeUnit.SECONDS)) workers.shutdownNow();
        } catch (InterruptedException ex) {
            workers.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
