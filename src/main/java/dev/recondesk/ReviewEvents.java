package dev.recondesk;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name = "recon.events.enabled", havingValue = "true")
class ReviewEvents implements AutoCloseable {
    static final String TOPIC = "recon.review.v1";
    static final String GROUP = "recon.review-projection.v1";
    private static final Logger log = LoggerFactory.getLogger(ReviewEvents.class);
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final String servers;
    private final ReviewOutboxPublisher publisher;
    private final ReviewEventConsumer consumer;

    ReviewEvents(JdbcTemplate db, PlatformTransactionManager manager, ObjectMapper json,
                 @Value("${recon.kafka.bootstrap.servers:kafka:9092}") String servers) {
        this.servers = servers;
        this.publisher = new ReviewOutboxPublisher(db, manager, json);
        this.consumer = new ReviewEventConsumer(new ReviewProjection(db), new ReviewQuarantine(db));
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

    boolean publishOne(KafkaProducer<String, String> producer) {
        return publisher.publishOne(producer, TOPIC);
    }

    private void consume() {
        try (var client = new KafkaConsumer<>(Map.of("bootstrap.servers", servers, "group.id", GROUP,
                "enable.auto.commit", false, "auto.offset.reset", "earliest", "default.api.timeout.ms", 10000,
                "request.timeout.ms", 5000), new ByteArrayDeserializer(), new ByteArrayDeserializer())) {
            client.subscribe(List.of(TOPIC));
            while (!workers.isShutdown()) consumer.pollOnce(client);
        }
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
