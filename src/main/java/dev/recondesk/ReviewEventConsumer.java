package dev.recondesk;

import dev.recondesk.ReviewQuarantine.Reason;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import tools.jackson.core.JacksonException;

final class ReviewEventConsumer {
    private final ReviewProjection projection;
    private final ReviewQuarantine quarantine;

    ReviewEventConsumer(ReviewProjection projection, ReviewQuarantine quarantine) {
        this.projection = projection;
        this.quarantine = quarantine;
    }

    void pollOnce(Consumer<byte[], byte[]> consumer) {
        var records = consumer.poll(Duration.ofMillis(500));
        if (records.isEmpty()) return;
        for (var record : records) accept(record);
        // Any failed database write escapes before this commit. The supervisor reopens the client.
        consumer.commitSync();
    }

    private void accept(ConsumerRecord<byte[], byte[]> record) {
        var offset = new ReviewOffset(record.topic(), record.partition(), record.offset());
        if (record.value() == null) {
            quarantine.reject(offset, Reason.TOMBSTONE);
            return;
        }
        ReviewChange event;
        try {
            event = ReviewChange.decode(record.value());
        } catch (CharacterCodingException ex) {
            quarantine.reject(offset, Reason.INVALID_UTF8);
            return;
        } catch (JacksonException | IllegalArgumentException ex) {
            quarantine.reject(offset, Reason.INVALID_EVENT);
            return;
        }
        if (!Arrays.equals(record.key(), event.caseId().toString().getBytes(StandardCharsets.UTF_8))) {
            quarantine.reject(offset, Reason.KEY_MISMATCH);
            return;
        }
        if (!projection.applyIfAudited(event, offset)) quarantine.reject(offset, Reason.AUDIT_MISMATCH);
    }
}
