# Recon Desk

Two reviewers see the same missing journal entry. One claims it. The other has already drafted a decision. Recon Desk keeps the draft, rejects the stale write and records which observation the owner used. It imports synthetic LedgerOps reports and never changes the source ledger or moves money.

**Java 21 · Spring Boot 4.2 · PostgreSQL 18 · Angular 22**

[One-page summary](docs/Recon-Desk.pdf) · [Offline interactive case study](docs/Recon-Desk.html) · [RC3 verification](docs/evidence/RC3.md) · [Private CI run](https://github.com/yy31104/recon-desk/actions/runs/48913560747)

![A review tied to the second row, with five expected entries, the source report and two audit events](docs/evidence/rc3/decision.png)

## Start locally

Use a POSIX shell, OpenSSL, curl and a running Docker Engine with BuildKit and recent Docker Compose. The first run downloads images and dependencies. Docker builds the Angular bundle and Java application. Choose one command in a fresh checkout.

| Command | Services | Browser | Generated password file |
| --- | --- | --- | --- |
| `./demo.sh up` | App and PostgreSQL | [Review desk](http://127.0.0.1:18080/) | `.env` |
| `./demo.sh full up` | App, PostgreSQL, Kafka, Prometheus and Grafana | [Review desk](http://127.0.0.1:18082/) · [Dashboard](http://127.0.0.1:13000/d/recon-desk) | `.env.full` |

The full demo has a separate Compose project, passwords and database volume. Use it alongside an older checkout to leave the existing database untouched. The basic command upgrades an existing basic database in place. Both start commands seed one open investigation and one pending settlement. Replays preserve saved decisions. The screenshot above is from a later, multi-observation test.

| User | Variable in the selected file | Access |
| --- | --- | --- |
| reviewer-alex | ALEX_PASSWORD | Claim and decide |
| reviewer-sam | SAM_PASSWORD | Competing reviewer |
| viewer | VIEWER_PASSWORD | Read only |
| reviewer-other | OTHER_PASSWORD | Separate workspace |
| operator | GRAFANA_PASSWORD | Grafana only, full mode |

Keep both files private. Stop with `./demo.sh down` or `./demo.sh full down`. To start over, **`./demo.sh reset --yes` or `./demo.sh full reset --yes` deletes the selected demo's volumes and generated credentials**. Never reuse these commands on a shared database.

## Three-minute demo

1. **0:00–0:45** — Sign in as Alex and Sam in separate browser profiles. Compare expected 1 with observed 0. Open the source JSON. The separate pending report has an empty issues array and an unassigned payment.
2. **0:45–1:30** — Type a draft as Sam. Claim as Alex. Try claiming from Sam's stale page. The API returns 409. Refresh the case. Alex owns it and Sam's draft is still visible.
3. **1:30–2:15** — As Alex, choose Escalate and record a reason. Reload the page. Both events name the reviewer and identify the evidence. The pending payment remains outstanding.
4. **2:15–3:00** — Sign in as viewer to inspect the history without write controls. In full mode, open Grafana and check scrape health, delivery backlog and the database pool. Give the first scrape a few seconds.

## Engineering decisions

* **Atomic review.** Spring Security supplies the workspace and actor. A conditional SQL update, an audit insert and an outbox insert commit together. One open version can have only one successful owner. An import advances the evidence revision under the same row lock. Decisions based on stale evidence fail with 409. Later reports leave a completed decision intact.
* **Precise evidence.** A report may have multiple observations for one case. Drafts and decisions identify the case, report and stored ordinal. History links back to a specific observation even if it is now on a different page. The source position is tracked separately from lock ordering. A full tab reload discards unsaved drafts.
* **Bounded reads.** JDBC reads two independent indexed queues. Spring Data JPA reads a single case. Each list returns 25 rows by default, up to 100. The pending queue trades extra writes and storage for a predictable lookup. The [evidence reader](docs/evidence/Evidence.md) pages through observations and can pin a single off-page selection.
* **Delivery.** A worker retries unpublished rows in case order. A Kafka consumer advances the local projection only for higher versions. PostgreSQL remains the source of truth. Rejected records enter [durable quarantine](docs/evidence/Quarantine.md) before offset commit. Disabled workers leave pending events in storage. There is no pruning policy.

## Verify

Use JDK 21, Docker and Node 24.15+ within the 24.x line. The browser runner creates and removes a separate Compose project per command. It never uses the active demo credentials.

```sh
./mvnw -B -ntp clean verify
(cd web && npm ci && npm run build && npx playwright install chromium)
node simulation/run.mjs --e2e
node simulation/run.mjs --replay
node simulation/verify.mjs
```

[Local results](docs/evidence/rc3/checks.txt) show **57 Java tests**, including 20 independent claim races, **7 Chromium scenarios** and **10 synthetic replay checks**. The first run downloads dependencies. After unpacking a release ZIP, `node simulation/verify.mjs docs/evidence/rc3/candidate` recomputes the saved checks with Node alone.

| Additional local exercise | Evidence |
| --- | --- |
| 800 paginated reads and 25 concurrent imports | [HTTP latency and order checks](docs/evidence/Concurrency.md) · [Earlier JDBC comparison](docs/evidence/Queue.md) |
| 50,000 observations in one case | [Index plans and cursor contract](docs/evidence/Evidence.md) |
| Kafka redelivery, stale events and malformed records | [Delivery](docs/evidence/Events.md) · [Quarantine](docs/evidence/Quarantine.md) |
| Live alert and acknowledgement | [12 Grafana panels and 16 queries](docs/evidence/AlertDrill.md) · [Setup](docs/evidence/Monitoring.md) |
| Eight Flyway migrations, application rollback and independent restore | [Upgrade log](ops/rehearsal/rc3-results.txt) · [Recovery drill](docs/evidence/Recovery.md) |

The [workflow](.github/workflows/ci.yml) supports manual runs. For a new release, regenerate the manifest with `sh docs/evidence/verify-inputs.sh` and update its digest in `ops/local_readiness.py` before verification. After initial creation of main, automatic runs require the repository variable `AUTO_CI=true`. Check the private repository's included allowance before enabling them. There is no automatic cloud deployment.

## Scope

This is a local portfolio demonstration with synthetic data, in-memory application sessions and a single optional Kafka broker. The exercise measures specific operations. It establishes neither human satisfaction nor production capacity. [LedgerOps v1.3.1 inputs and attribution](fixtures/ledgerops/README.md) · [Contract](docs/contract.md) · [Historical RC1 checks](docs/evidence/J3.md) · [API examples](docs/evidence/J2.md)
