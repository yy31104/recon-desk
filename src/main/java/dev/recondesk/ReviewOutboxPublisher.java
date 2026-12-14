package dev.recondesk;

import java.util.UUID;
import java.util.concurrent.ExecutionException;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.KafkaException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

final class ReviewOutboxPublisher {
    private static final Logger log = LoggerFactory.getLogger(ReviewOutboxPublisher.class);
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final ObjectMapper json;

    ReviewOutboxPublisher(JdbcTemplate db, PlatformTransactionManager manager, ObjectMapper json) {
        this.db = db;
        this.transaction = new TransactionTemplate(manager);
        this.json = json;
    }

    // Lock one outbox row only. A second worker may serve another case, never its successor.
    boolean publishOne(Producer<String, String> producer, String topic) {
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
                """, (rs, i) -> new ReviewChange(rs.getObject(1, UUID.class), rs.getInt(2),
                    InvestigationState.valueOf(rs.getString(3))));
            if (ready.isEmpty()) return false;
            var event = ready.getFirst();
            try {
                producer.send(new ProducerRecord<>(topic, event.caseId().toString(),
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
}
