package dev.recondesk;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Profile("monitoring")
class ReviewMetrics {
    private record Sample(long pending, double age, long retrying, long unprojected, int quarantineOpen) {}

    private final JdbcTemplate db;
    private volatile Sample sample = new Sample(0, 0, 0, 0, 0);
    private volatile boolean available;

    ReviewMetrics(JdbcTemplate db, MeterRegistry registry,
                  @Value("${recon.events.enabled:false}") boolean enabled) {
        this.db = db;
        registry.gauge("recon.events.enabled", enabled ? 1 : 0);
        registry.gauge("recon.outbox.pending", this, m -> m.sample.pending());
        registry.gauge("recon.outbox.oldest.seconds", this, m -> m.sample.age());
        registry.gauge("recon.outbox.retrying", this, m -> m.sample.retrying());
        registry.gauge("recon.consumer.unprojected", this, m -> m.sample.unprojected());
        registry.gauge("recon.consumer.quarantine.open", this, m -> m.sample.quarantineOpen());
        registry.gauge("recon.sample.up", this, m -> m.available ? 1 : 0);
    }

    // Sample once per interval, independent of scrape traffic and dashboard refreshes.
    @Scheduled(fixedDelay = 5000)
    void sample() {
        try {
            sample = db.queryForObject("""
                SELECT count(*) FILTER (WHERE o.published_at IS NULL),
                       greatest(0, extract(epoch FROM now() -
                           min(o.created_at) FILTER (WHERE o.published_at IS NULL))),
                       count(*) FILTER (WHERE o.published_at IS NULL AND o.attempts > 0),
                       count(*) FILTER (WHERE o.published_at IS NOT NULL AND coalesce(p.version, 0) < o.version),
                       EXISTS (SELECT FROM review_event_quarantine WHERE acknowledged_at IS NULL)::integer
                  FROM review_outbox o LEFT JOIN review_projection p USING (case_id)
                """, (row, n) -> new Sample(row.getLong(1), row.getDouble(2), row.getLong(3), row.getLong(4), row.getInt(5)));
            available = true;
        } catch (DataAccessException failure) {
            available = false;
        }
    }
}
