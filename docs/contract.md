# LedgerOps match import

POST the original UTF-8 bytes of one synthetic [v1.3.1 match report](https://github.com/yy31104/ledgerops/blob/v1.3.1/src/ledgerops/reconciliation/__init__.py) as `application/json` to `/reports`. Preserve the final newline. The CLI's **0** and **1** both yield usable reports. Never submit exit **2** or the `read` publication wrapper with a nested `result`.

* Require COMPLETE, usable, report/parser/manifest version 1 and rule ledgerops.reconciliation.v1. Check UUIDs, repeated identity and date/window fields, source digests, matcher revision and the arrays used for triage. Reject unsupported versions, missing issue keys, contradictions and malformed JSON with 400 before writing. Null actual or expected values are evidence when explicitly present. Never infer a missing identifier.
* The server hashes the **original bytes** with SHA-256. A new (workspace, provider namespace, digest) returns 201. An exact retry returns 200 with the same report ID and adds no evidence. Different encodings of equivalent JSON are distinct reports. GET /reports/{id} returns the exact input.
* Each issue is an immutable observation. Identify the investigation by workspace, namespace, scope, category, object_id and field. Add business_date only for SETTLEMENT_WINDOW. Keep one investigation per key, including after closure. Later observations append without deciding or reopening a case. TIMING_ONLY concerns dates, never an inferred loss.
* GET /cases separates investigations from pending settlement evidence. Each unsettled_provider_key is shown with its source report even when issues is empty. These are historical observations, never a current balance or an all-clear signal. GET /cases/{id} includes expected and actual JSON values and report provenance.
* This importer trusts the operator's synthetic output. It does not authenticate upstream statements, rerun reconciliation, or update LedgerOps.

## Review and queue contract

`GET /cases` returns [two independently paged lists](pagination.md) without global totals. `GET /cases/{id}` returns the case, one page of observations and a positive `evidenceRevision` for cases with evidence. Read another page with `?cursor=…&limit=25`. Limits are 1–100. To restore a selection, supply both `focusReportId` and `focusOrdinal`. An off-page selection appears separately as `focused`. See [how evidence revisions are checked](design.md#follow-the-transaction).

Each observation has an immutable audit identity within a case, made up of the report UUID and zero-based `ordinal`. The importer sorts issues for lock ordering. “Evidence row 2” means ordinal 1. Use `sourceIndex` for the original zero-based `issues[]` position. A null value means the original position was never recorded.

### Claim and decide

`POST /cases/{id}/claim` accepts `version`, `reportId` and `ordinal`. A claim establishes ownership. The client must read the evidence again before deciding. For example, the owner of a version 1 case with 31 observations can cite the last observation of an earlier 30-row report in `POST /cases/{id}/decisions`.

```json
{
  "version": 1,
  "reportId": "40000000-0000-4000-8000-000000000003",
  "ordinal": 29,
  "evidenceRevision": 31,
  "decision": "ESCALATED",
  "reason": "The last row of the first statement disagrees with the ledger export."
}
```

Use the actual IDs and revision returned by the service. Decide with an explicit RESOLVED or ESCALATED choice and a nonblank reason of at most 1,000 characters. The atomic update checks the owner, state, version and evidence count under the same row lock used by imports. An identical report replay leaves the revision unchanged. Approval of a particular row does not imply the reviewer inspected every page.

| Situation | Result |
| --- | --- |
| Missing ordinal | Accepted only for a unique case and report match |
| Missing or null evidence revision on a decision | Legacy compatibility only when the case has one observation |
| Invalid shape, nonpositive revision or unrelated evidence on an otherwise valid transition | 400, no change |
| Stale evidence, version or ownership conflict | 409, no change. Refresh, check evidence and make a new explicit choice |
| Viewer write or case in another workspace | 403 for viewer writes, 404 for a hidden case |
| Database failure | 500 with an incident UUID in the body and `X-Incident-Id`. Use the matching application log entry to identify the failure class |
| Uncertain network result | Refresh case and history before any manual retry. The browser retries reads only |

A successful review creates an audit event and an [outbox row](design.md#follow-the-transaction) in the same transaction. `GET /cases/{id}/history` includes the actor, state, timestamp, reason, report ID, ordinal and the committed evidence count. Events from earlier binaries have null counts. New evidence after closure leaves both the decision and its original count unchanged. The optional consumer maintains a derived projection and [isolates rejected records](quarantine.md). PostgreSQL serves reads independently of Kafka.
