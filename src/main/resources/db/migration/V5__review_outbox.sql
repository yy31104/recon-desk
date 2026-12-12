-- The immutable audit row is the event. Keep only delivery state in the outbox.
CREATE TABLE review_outbox (
    case_id uuid NOT NULL,
    version integer NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    published_at timestamptz,
    attempts integer NOT NULL DEFAULT 0,
    next_attempt_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (case_id, version),
    FOREIGN KEY (case_id, version) REFERENCES case_events
);
CREATE INDEX review_outbox_due ON review_outbox (next_attempt_at, case_id, version)
    WHERE published_at IS NULL;

CREATE FUNCTION enqueue_review() RETURNS trigger LANGUAGE plpgsql
SET search_path FROM CURRENT AS $$
BEGIN
    INSERT INTO review_outbox (case_id, version) VALUES (NEW.case_id, NEW.version);
    RETURN NEW;
END;
$$;
CREATE TRIGGER enqueue_review_event AFTER INSERT ON case_events
    FOR EACH ROW EXECUTE FUNCTION enqueue_review();

-- An upgrade may already have committed claims or decisions.
INSERT INTO review_outbox (case_id, version, created_at)
    SELECT case_id, version, occurred_at FROM case_events;

CREATE TABLE review_projection (
    case_id uuid PRIMARY KEY,
    version integer NOT NULL,
    state text NOT NULL,
    projected_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (case_id, version) REFERENCES case_events
);
