# Recon Desk

A provider reports a payout. The ledger export contains zero of the one expected journal entries. Two reviewers open the discrepancy at once. Who can decide it, and which report informed that decision?

Recon Desk imports **synthetic LedgerOps match reports** and keeps a review history. It has no banking connection, access to the source ledger or authority to move money.

![An open investigation showing the expected and observed journal counts, a separate pending payment and the review controls](docs/evidence/review.png)

## Start locally

Use a POSIX shell, curl, OpenSSL and running Docker with BuildKit and modern Compose v2 or later. Allow port 18080 on loopback. The first build needs internet access to public images and package registries. No host JDK or Node installation is needed for the demo.

```sh
./demo.sh up
```

Open [Recon Desk](http://127.0.0.1:18080/). The command generates local passwords in the ignored, owner-readable `.env`, starts PostgreSQL 18, applies Flyway migrations and posts two original reports. Keep that file private. The first local build took 65.56 s with base images already present. A clean RC1 directory with cached dependencies took 23.695 s. Allow extra time for downloads before presenting.

| Login | Local password variable | Use |
| --- | --- | --- |
| reviewer-alex | ALEX_PASSWORD | Claim and decide |
| reviewer-sam | SAM_PASSWORD | Competing reviewer |
| viewer | VIEWER_PASSWORD | Read-only access |
| reviewer-other | OTHER_PASSWORD | Empty, separate workspace |

## Three-minute demo

1. **0:00–0:45** — Sign in as Alex and Sam in separate browser profiles, or use one private window. Both should see the same open case. Show the journal count, open **Source JSON** and point out the separate **Pending settlement** report with an empty issues array.
2. **0:45–1:30** — Type a draft reason as Sam. Click **Claim case** as Alex. Without refreshing Sam's page, click **Claim case** as Sam. The server returns 409. Click **Refresh case**. Alex owns it and Sam's draft is still visible.
3. **1:30–2:20** — As Alex, select **Escalate**, enter “Provider reports a payout but the journal entry is missing.” and click **Record decision**. Reload. The two events identify the reviewer and link to the original evidence.
4. **2:20–3:00** — Refresh Sam's queue. Sign in as viewer to show the same history without write controls. The decision changed only the investigation.

`./demo.sh down` stops the project and retains data. Running `./demo.sh up` again replays the seeds safely. For a fresh demo, **`./demo.sh reset --yes` deletes this Compose project's database volume and generated credentials**. Then run the start command again.

## Design and verification

Angular 22 runs on the same origin as one Java 21 Spring Boot service. Spring Security supplies identity and workspace. Spring Data JPA reads the queue. Conditional PostgreSQL updates and the corresponding audit inserts commit together. **One open version can have only one successful owner.** A stale update returns 409 without writing an event. The client preserves the draft and requires explicit refresh.

The [local RC1 run](docs/evidence/RC1-tests.txt) passed 37 Java checks, including 20 independent two-reviewer races with exactly one winner each. Four Chromium tests passed against the packaged app in 2.4 s. The [CI workflow](.github/workflows/ci.yml) has not run on a hosted runner.

```sh
# Java 21 and Docker. Each integration suite provisions a disposable database.
./mvnw -B clean verify

# Node 24.15+ within the 24.x line. Start with a fresh OPEN demo.
cd web
npm ci
npm run build
npx playwright install chromium
npm run e2e
```

The browser tests leave the seed case escalated. They use the generated passwords and the default loopback URL. See [release evidence](docs/evidence/J3.md) for restart checks and the exact source revision.

**Tradeoff.** A case key stays reserved after a decision. A late report can add evidence without reopening a case. A genuinely recurring problem with the same key would require an explicit new-episode policy. Pending keys describe individual source snapshots. This small, unpaginated local queue has no SSO, automatic settlement tracking or upstream signature verification.

[Input contract](docs/contract.md) · [Capture, attribution and hashes](fixtures/ledgerops/README.md) · [Import checks](docs/evidence/J1.md) · [Decision checks and API examples](docs/evidence/J2.md) · [Mobile screenshot](docs/evidence/review-mobile.png)
