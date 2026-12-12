-- Testcontainers only. Pass a multiple of 25 as :scale. These are storage
-- fixtures for ordered reads, not reports intended for HTTP import.
CREATE TEMP TABLE queue_sample AS
SELECT n, md5('case/' || n)::uuid AS case_id, md5('report/' || n)::uuid AS report_id,
       CASE WHEN n <= :scale THEN '10000000-0000-4000-8000-000000000001'::uuid
            ELSE '10000000-0000-4000-8000-000000000002'::uuid END AS workspace,
       '00000000-0000-4000-8000-000000000100'::uuid AS provider,
       timestamptz '2026-03-29 03:00:00.123456+00' - ((n-1)/5000) * interval '1 second' AS stamp
FROM generate_series(1, :scale + :scale/5) AS n;

INSERT INTO investigations (id, workspace, provider, created_at, scope, category, field, object_id)
SELECT case_id, workspace, provider, stamp, 'INVENTORY', 'MISSING_INTERNAL', 'journal_count', case_id::text
FROM queue_sample;

INSERT INTO reports (id, workspace, provider, imported_at, business_date, digest, payload,
                     matcher_revision, statement_version, reconciled)
SELECT report_id, workspace, provider, stamp, date '2026-03-29',
       encode(sha256(report_id::text::bytea), 'hex'), report_id::text::bytea, repeat('a', 40), 1, false
FROM queue_sample;

-- Four reports out of five have no pending keys. Every fifth has five.
INSERT INTO pending_settlements (report_id, provider_key)
SELECT report_id, 'v1.' || provider || '.' || workspace || '.' || md5(n || '/' || k)::uuid
FROM queue_sample CROSS JOIN generate_series(1, 5) AS k
WHERE n % 5 = 0;

DROP TABLE pg_temp.queue_sample;
