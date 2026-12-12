-- Negative test only. PostgreSQL must roll this DDL back with the failing statement.
CREATE TABLE rejected_candidate_probe (id integer PRIMARY KEY);
SELECT 1 / 0;
