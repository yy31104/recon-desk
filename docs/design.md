# How a review becomes an audit event

Two requests can fail with the same HTTP status for different reasons. Sam loses the claim because someone else now owns the case. Alex owns it but reads an outdated set of observations. Both receive **409**. Neither failed request adds history or a delivery record.

[Review sequence](review-sequence.svg) · [Investigation states](investigation-state.svg) · [Reproduce the checks](checks.md)

## Follow the transaction

![Alex claims a case, Sam loses a competing claim, and a new observation forces Alex to review the evidence again.](review-sequence.svg)

The diagram combines the [two-reviewer race](../src/test/java/dev/recondesk/OwnershipTest.java#L99) with the [import and decision race](../src/test/java/dev/recondesk/EvidenceDecisionTest.java#L52). Either reviewer can win the first race. The import test waits for PostgreSQL to report a blocked writer before committing the new evidence.

1. [ReviewController](../src/main/java/dev/recondesk/ReviewController.java) binds and validates the request. It obtains the operator from the authenticated session. The client cannot choose an owner in the request body.
2. Spring starts a transaction on entry to [claimCase](../src/main/java/dev/recondesk/ReviewService.java#L35) or [makeDecision](../src/main/java/dev/recondesk/ReviewService.java#L41). The [repository](../src/main/java/dev/recondesk/InvestigationRepository.java#L22) attempts the conditional update first. A subsequent lookup distinguishes a missing or out-of-workspace case (404) from a conflict on a visible case (409).
3. [AuditRepository](../src/main/java/dev/recondesk/AuditRepository.java#L15) must select exactly one observation. The report ID and ordinal identify the row. A legacy request may omit the ordinal only when one row matches. An ambiguous selection causes a 400 and rolls back the update.
4. The [outbox trigger](../src/main/resources/db/migration/V5__review_outbox.sql#L22) adds the event key inside the same transaction. Spring commits after the public service method returns successfully and before the HTTP response is sent. An audit or outbox failure rolls the transaction back. A lost HTTP response can still follow a successful commit.
5. [ReviewHistoryReader](../src/main/java/dev/recondesk/ReviewHistoryReader.java) reads committed events by version. The UI can use that history to confirm the result of a request whose response was lost.

## Read the two counters

![An open case can be claimed once. The owner can either resolve or escalate. A change to the evidence alone never changes the case state.](investigation-state.svg)

| Stored value | What changes it | How the application uses it |
| --- | --- | --- |
| `version` | Each successful review action adds one. | Version 0 is open, 1 is claimed and 2 is terminal. [Database constraints](../src/main/resources/db/migration/V2__review_ownership.sql#L5) also check ownership. |
| `evidence_revision` | The [import trigger](../src/main/resources/db/migration/V6__case_evidence.sql#L44) adds the number of new observations for the case. | A decision must match the reviewed count. The import updates the same case row, so a waiting decision rechecks that count. An omitted revision means one observation. |
| `report_id` and `ordinal` | Each audit insert stores its selected row. | History preserves the original reference even if later reports add evidence. An exact report replay adds no observations. |

The [state enum](../src/main/java/dev/recondesk/InvestigationState.java) has four values. The decision input has only two. JPA stores the [state name](../src/main/java/dev/recondesk/Investigation.java#L26). JDBC, HTTP and event records use the same names. Only claims and decisions produce review events.

## Who owns what?

An observation comes from one report. The same investigation can collect evidence from many reports. Each case event belongs to one investigation and references one particular observation. The owner is the reviewer who won the claim. The audit actor is the identity recorded at the time of the action. The database preserves these records with foreign keys and immutability triggers.

Spring manages the controller, service and repositories. When event delivery is enabled, [ReviewEvents](../src/main/java/dev/recondesk/ReviewEvents.java) owns the worker threads and Kafka client lifetimes. Four collaborators handle the work.

| Component | Responsibility |
| --- | --- |
| [ReviewOutboxPublisher](../src/main/java/dev/recondesk/ReviewOutboxPublisher.java) | Lock the next eligible outbox row, wait for the broker acknowledgement and mark delivery or schedule another attempt. Pending versions of the same case stay in order. |
| [ReviewEventConsumer](../src/main/java/dev/recondesk/ReviewEventConsumer.java) | Check the message key and payload, then commit the batch offset only after all database writes finish. |
| [ReviewProjection](../src/main/java/dev/recondesk/ReviewProjection.java) | Check the audit record, exclude rejected offsets and advance the projection only to a higher version. |
| [ReviewQuarantine](../src/main/java/dev/recondesk/ReviewQuarantine.java) | Store a bounded rejection reason once per topic, partition and offset. The storage method receives only these coordinates and the reason. |

Kafka delivery is **at least once**. A broker acknowledgement can precede a failed database commit. The [delivery test](../src/test/java/dev/recondesk/ReviewEventsTest.java) forces this condition, then delivers an older version again. The sequence `1, 1, 2, 1` leaves the projection at 2. The [quarantine test](../src/test/java/dev/recondesk/ReviewQuarantineTest.java) separately checks that a rejected offset stays rejected after a later audit match.
