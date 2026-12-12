CREATE TABLE reports (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    workspace uuid NOT NULL,
    provider uuid NOT NULL,
    digest text NOT NULL CHECK (digest ~ '^[0-9a-f]{64}$'),
    payload bytea NOT NULL,
    business_date date NOT NULL,
    statement_version bigint NOT NULL CHECK (statement_version > 0),
    matcher_revision text NOT NULL,
    reconciled boolean NOT NULL,
    imported_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (workspace, provider, digest),
    UNIQUE (workspace, provider, id)
);

CREATE TABLE investigations (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    workspace uuid NOT NULL,
    provider uuid NOT NULL,
    scope text NOT NULL CHECK (scope IN ('INVENTORY','SETTLEMENT_WINDOW')),
    category text NOT NULL,
    object_id text NOT NULL,
    field text NOT NULL,
    window_date date,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK ((scope = 'SETTLEMENT_WINDOW') = (window_date IS NOT NULL)),
    UNIQUE NULLS NOT DISTINCT (workspace, provider, scope, category, object_id, field, window_date),
    UNIQUE (workspace, provider, id)
);

CREATE TABLE observations (
    workspace uuid NOT NULL,
    provider uuid NOT NULL,
    report_id uuid NOT NULL,
    ordinal integer NOT NULL,
    case_id uuid NOT NULL,
    expected jsonb NOT NULL,
    actual jsonb NOT NULL,
    refs jsonb NOT NULL,
    PRIMARY KEY (report_id, ordinal),
    FOREIGN KEY (workspace, provider, report_id) REFERENCES reports(workspace, provider, id),
    FOREIGN KEY (workspace, provider, case_id) REFERENCES investigations(workspace, provider, id)
);
CREATE INDEX observations_by_case ON observations (workspace, case_id, report_id);

CREATE TABLE pending_settlements (
    report_id uuid NOT NULL REFERENCES reports,
    provider_key text NOT NULL,
    PRIMARY KEY (report_id, provider_key)
);

CREATE FUNCTION reject_evidence_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Evidence is append-only';
END;
$$;

CREATE TRIGGER fixed_reports BEFORE UPDATE OR DELETE ON reports
    FOR EACH ROW EXECUTE FUNCTION reject_evidence_change();
CREATE TRIGGER fixed_observations BEFORE UPDATE OR DELETE ON observations
    FOR EACH ROW EXECUTE FUNCTION reject_evidence_change();
CREATE TRIGGER fixed_pending BEFORE UPDATE OR DELETE ON pending_settlements
    FOR EACH ROW EXECUTE FUNCTION reject_evidence_change();
