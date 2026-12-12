-- Keep the existing immutable report/ordinal pairs used by case_events.
-- Older writers can omit source_index. Historical JSON positions are unknown.
ALTER TABLE investigations ADD COLUMN evidence_revision bigint NOT NULL DEFAULT 0
    CHECK (evidence_revision >= 0);
ALTER TABLE observations ADD COLUMN source_index integer CHECK (source_index >= 0);
CREATE UNIQUE INDEX observations_source_position ON observations (report_id, source_index)
    WHERE source_index IS NOT NULL;

-- A small ordering table avoids rewriting immutable observations and keeps
-- large JSON values out of the index. The V1 report timestamp is immutable.
CREATE TABLE observation_order (
    workspace uuid NOT NULL,
    case_id uuid NOT NULL,
    imported_at timestamptz NOT NULL,
    report_id uuid NOT NULL,
    ordinal integer NOT NULL,
    PRIMARY KEY (report_id, ordinal),
    FOREIGN KEY (case_id, report_id, ordinal) REFERENCES observations(case_id, report_id, ordinal)
);

-- The ALTER TABLE locks protect this backfill until Flyway commits.
INSERT INTO observation_order (workspace, case_id, imported_at, report_id, ordinal)
SELECT o.workspace, o.case_id, r.imported_at, o.report_id, o.ordinal
FROM observations o JOIN reports r ON r.id = o.report_id;

UPDATE investigations i SET evidence_revision = prior.total
FROM (SELECT case_id, count(*) AS total FROM observation_order GROUP BY case_id) prior
WHERE prior.case_id = i.id;

CREATE INDEX observation_order_by_case
    ON observation_order (workspace, case_id, imported_at DESC, report_id, ordinal);
CREATE TRIGGER fixed_observation_order BEFORE UPDATE OR DELETE ON observation_order
    FOR EACH ROW EXECUTE FUNCTION reject_evidence_change();

CREATE FUNCTION record_observation_batch() RETURNS trigger LANGUAGE plpgsql
SET search_path FROM CURRENT AS $$
BEGIN
    INSERT INTO observation_order (workspace, case_id, imported_at, report_id, ordinal)
    SELECT o.workspace, o.case_id, r.imported_at, o.report_id, o.ordinal
    FROM new_observations o JOIN reports r ON r.id = o.report_id;

    -- One update per affected case per statement. It locks the same row as
    -- the reviewer's conditional UPDATE and increments the committed value.
    UPDATE investigations i SET evidence_revision = i.evidence_revision + added.total
    FROM (SELECT case_id, count(*) AS total FROM new_observations GROUP BY case_id) added
    WHERE i.id = added.case_id;
    RETURN NULL;
END;
$$;
CREATE TRIGGER index_observation_batch AFTER INSERT ON observations
    REFERENCING NEW TABLE AS new_observations
    FOR EACH STATEMENT EXECUTE FUNCTION record_observation_batch();
