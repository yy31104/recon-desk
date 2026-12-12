-- A report can have no pending keys or thousands. Index only pending rows,
-- including the report's immutable workspace and import time in the sort key.
CREATE TABLE pending_queue (
    workspace uuid NOT NULL,
    imported_at timestamptz NOT NULL,
    report_id uuid NOT NULL,
    provider_key text NOT NULL,
    provider uuid NOT NULL,
    business_date date NOT NULL,
    PRIMARY KEY (report_id, provider_key),
    FOREIGN KEY (report_id, provider_key) REFERENCES pending_settlements
);

-- Retain Flyway's schema when the inserting connection has a different search path.
CREATE FUNCTION index_pending_key() RETURNS trigger LANGUAGE plpgsql
SET search_path FROM CURRENT AS $$
BEGIN
    INSERT INTO pending_queue (workspace, imported_at, report_id, provider_key, provider, business_date)
    SELECT workspace, imported_at, id, NEW.provider_key, provider, business_date
    FROM reports WHERE id = NEW.report_id;
    IF NOT FOUND THEN RAISE EXCEPTION 'Missing pending report'; END IF;
    RETURN NEW;
END;
$$;

-- Install the trigger before the backfill. The trigger DDL locks out concurrent
-- writers to the source until this Flyway transaction commits.
CREATE TRIGGER index_new_pending AFTER INSERT ON pending_settlements
    FOR EACH ROW EXECUTE FUNCTION index_pending_key();

INSERT INTO pending_queue (workspace, imported_at, report_id, provider_key, provider, business_date)
SELECT r.workspace, r.imported_at, r.id, p.provider_key, r.provider, r.business_date
FROM pending_settlements p JOIN reports r ON r.id = p.report_id;

CREATE INDEX pending_workspace_queue
    ON pending_queue (workspace, imported_at DESC, report_id, provider_key);

CREATE TRIGGER fixed_pending_queue BEFORE UPDATE OR DELETE ON pending_queue
    FOR EACH ROW EXECUTE FUNCTION reject_evidence_change();
