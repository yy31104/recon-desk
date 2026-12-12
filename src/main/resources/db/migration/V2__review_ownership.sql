ALTER TABLE investigations
    ADD COLUMN state text NOT NULL DEFAULT 'OPEN',
    ADD COLUMN owner text,
    ADD COLUMN version integer NOT NULL DEFAULT 0,
    ADD CONSTRAINT valid_ownership CHECK (
        (state = 'OPEN' AND owner IS NULL AND version = 0) OR
        (state = 'CLAIMED' AND owner IS NOT NULL AND btrim(owner) <> '' AND version = 1) OR
        (state IN ('RESOLVED', 'ESCALATED') AND owner IS NOT NULL AND btrim(owner) <> '' AND version = 2)
    );

-- Tie each recorded transition to evidence for precisely this investigation.
ALTER TABLE observations ADD UNIQUE (case_id, report_id, ordinal);
CREATE TABLE case_events (
    case_id uuid NOT NULL,
    version integer NOT NULL,
    state text NOT NULL,
    actor text NOT NULL CHECK (btrim(actor) <> ''),
    reason text,
    report_id uuid NOT NULL,
    ordinal integer NOT NULL,
    occurred_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (case_id, version),
    FOREIGN KEY (case_id, report_id, ordinal) REFERENCES observations(case_id, report_id, ordinal),
    CHECK (
        (version = 1 AND state = 'CLAIMED' AND reason IS NULL) OR
        (version = 2 AND state IN ('RESOLVED', 'ESCALATED') AND reason IS NOT NULL
         AND length(btrim(reason)) BETWEEN 1 AND 1000)
    )
);
CREATE TRIGGER fixed_history BEFORE UPDATE OR DELETE ON case_events
    FOR EACH ROW EXECUTE FUNCTION reject_evidence_change();
