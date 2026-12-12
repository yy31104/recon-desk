# LedgerOps match import

POST the original UTF-8 bytes of one synthetic [v1.3.1 match report](https://github.com/yy31104/ledgerops/blob/v1.3.1/src/ledgerops/reconciliation/__init__.py) as `application/json` to `/reports`. Preserve the final newline. The CLI's **0** and **1** both yield usable reports. Never submit exit **2** or the `read` publication wrapper with a nested `result`.

* Require COMPLETE, usable, report/parser/manifest version 1 and rule ledgerops.reconciliation.v1. Check UUIDs, repeated identity and date/window fields, source digests, matcher revision and the arrays used for triage. Reject unsupported versions, missing issue keys, contradictions and malformed JSON with 400 before writing. Null actual or expected values are evidence when explicitly present. Never infer a missing identifier.
* The server hashes the **original bytes** with SHA-256. A new (workspace, provider namespace, digest) returns 201. An exact retry returns 200 with the same report ID and adds no evidence. Different encodings of equivalent JSON are distinct reports. GET /reports/{id} returns the exact input.
* Each issue is an immutable observation. Identify the investigation by workspace, namespace, scope, category, object_id and field. Add business_date only for SETTLEMENT_WINDOW. Keep one investigation per key, including after closure. Later observations append without deciding or reopening a case. TIMING_ONLY concerns dates, never an inferred loss.
* GET /cases separates investigations from pending settlement evidence. Each unsettled_provider_key is shown with its source report even when issues is empty. These are historical observations, never a current balance or an all-clear signal. GET /cases/{id} includes expected and actual JSON values and report provenance.
* This importer trusts the operator's synthetic output. It does not authenticate upstream statements, rerun reconciliation, or update LedgerOps.

## RC2 review and queue contract

GET /cases returns two independently paged lists. See [cursor parameters and ordering](evidence/Queue.md). The response contains no global totals. GET /cases/{id} returns all observations with a zero-based stored ordinal. The importer sorts by investigation key before assigning ordinals for consistent lock order. “Evidence row 2” means stored ordinal 1 in that report. It may differ from the position in the original JSON issues array.

Both POST /cases/{id}/claim and POST /cases/{id}/decisions accept a version, reportId and ordinal. A decision also requires an explicit RESOLVED or ESCALATED choice and a nonblank reason. A missing ordinal works only when exactly one observation matches the case and report. Ambiguous, unrelated or invalid evidence yields 400 for an otherwise valid transition. A stale or disallowed state change returns 409. Neither writes an event. GET /cases/{id}/history includes reportId and ordinal on each successful transition. Existing RC1 observations keep their original ordinals.

A successful review creates a durable [outbox row](evidence/Events.md) before commit. The optional local consumer maintains a derived projection. Queue responses and audit history are read from PostgreSQL independently of broker availability.
