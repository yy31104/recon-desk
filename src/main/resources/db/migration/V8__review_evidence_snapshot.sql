-- Older binaries can still append audit records. Never guess which
-- evidence was available when a pre-RC3 review took place.
ALTER TABLE case_events ADD COLUMN evidence_revision bigint CHECK (evidence_revision > 0);
