# Recon Desk

[![Build and tests](https://github.com/yy31104/recon-desk/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/yy31104/recon-desk/actions/workflows/ci.yml)

Recon Desk helps reviewers investigate payment discrepancies. A reviewer can claim a case, compare the ledger with a provider report and resolve or escalate the mismatch. Every decision points back to the exact report row the reviewer saw.

**Java 21 · Spring Boot · PostgreSQL · Angular · Kafka**

[Run locally](#run-locally) · [Architecture](docs/design.md) · [API](docs/contract.md) · [Tests](docs/checks.md) · [Query plans](docs/pagination.md) · [One-page walkthrough](docs/review.pdf)

![A missing journal entry with the expected and observed counts, the reviewer and a two-step audit history.](docs/review.png)

The demo uses synthetic [LedgerOps reports](fixtures/ledgerops/README.md). Reviewing a discrepancy never moves funds or changes the ledger.

## What happens when two people claim one case?

Alex and Sam both open a case at version 0. Alex’s request reaches the database first. The update checks the case ID, workspace, state and version, then assigns Alex and advances the version. Sam’s update no longer matches. The API returns `409 Conflict` and the browser retains Sam’s draft.

The [concurrency test](src/test/java/dev/recondesk/OwnershipTest.java#L99) starts both requests at once for each of 20 fresh cases. Either reviewer can win. The test checks the HTTP responses, the stored owner and the single claim event.

## How a decision survives failures

- **New evidence arrives.** An import can append a row while the reviewer is deciding. The [evidence check](src/test/java/dev/recondesk/EvidenceDecisionTest.java#L52) rejects a decision based on an older revision and leaves the existing owner in place.
- **An audit write fails.** [ReviewService](src/main/java/dev/recondesk/ReviewService.java) wraps the [state change](src/main/java/dev/recondesk/InvestigationRepository.java), [audit entry](src/main/java/dev/recondesk/AuditRepository.java) and [outbox insert](src/main/resources/db/migration/V5__review_outbox.sql) in one PostgreSQL transaction. A failure rolls back the whole decision.
- **Kafka goes offline.** The [publisher](src/main/java/dev/recondesk/ReviewOutboxPublisher.java) retries stored events. The [consumer](src/main/java/dev/recondesk/ReviewEventConsumer.java) applies newer versions and [isolates malformed messages](docs/quarantine.md).

[Transaction sequence](docs/review-sequence.svg) · [Case states](docs/investigation-state.svg) · [Database recovery](docs/checks.md#recovery-and-rollback)

## Paging through 100,000 cases

In a local PostgreSQL test, retrieving the page after case 94,975 took **16.96 ms with OFFSET** and **1.13 ms with a cursor** at the median. Both paths returned the same ordered rows. The [benchmark](docs/pagination.md) includes the cursor lookup, sample counts, query plans and the cost of the extra index.

## Run locally

Use a fresh checkout with Docker Compose, BuildKit, a POSIX shell, curl and OpenSSL. Run from the repository root with `COMPOSE_PROJECT_NAME` unset.

```sh
RECON_PORT=18084 ./demo.sh up
```

Open [Recon Desk](http://127.0.0.1:18084/) in two browser profiles. The script generates local sign-in details in `.env`.

1. Sign in as `reviewer-alex` and `reviewer-sam` using the respective `ALEX_PASSWORD` and `SAM_PASSWORD` values.
2. Open **Missing internal entry** in both profiles. Claim it as Alex, then try the same action as Sam.
3. As Alex, select the report row and record a reason for escalation. Open **Review history** to see the claim and decision.

Stop the app with `RECON_PORT=18084 ./demo.sh down`. The local volume keeps the case history. The [test guide](docs/checks.md) covers browser tests, the scripted replay, optional Kafka delivery and Grafana monitoring.

## License

[MIT](LICENSE) · [Third-party notices](THIRD_PARTY.md)
