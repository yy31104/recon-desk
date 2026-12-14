package dev.recondesk;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class ReviewService {
    private final InvestigationRepository cases;
    private final AuditRepository audit;

    ReviewService(InvestigationRepository cases, AuditRepository audit) {
        this.cases = cases;
        this.audit = audit;
    }

    record Claim(@NotNull @PositiveOrZero Integer version, @NotNull UUID reportId,
                 @PositiveOrZero Integer ordinal) {}

    record Decide(@NotNull @PositiveOrZero Integer version, @NotNull UUID reportId, @PositiveOrZero Integer ordinal,
                  @Positive Long evidenceRevision, @NotNull ReviewDecision decision,
                  @NotBlank @Size(max = 1000) @Pattern(regexp = "[^\\x00]+") String reason) {
        // A legacy client could see the entire set only when it contained one row.
        long reviewedRevision() {
            return evidenceRevision == null ? 1L : evidenceRevision;
        }
    }

    @Transactional
    public CaseSummary claimCase(Operator user, UUID id, Claim request) {
        int updated = cases.claimIfAvailable(user, id, request.version());
        return recordResult(user, id, updated, request.reportId(), request.ordinal(), null);
    }

    @Transactional
    public CaseSummary makeDecision(Operator user, UUID id, Decide request) {
        int updated = cases.decideIfCurrent(user, id, request.version(), request.reviewedRevision(), request.decision());
        return recordResult(user, id, updated, request.reportId(), request.ordinal(), request.reason().strip());
    }

    private CaseSummary recordResult(Operator user, UUID id, int updated, UUID reportId, Integer ordinal, String reason) {
        // Only a case visible in this workspace can produce a conflict.
        var item = cases.requireVisible(user.workspace(), id);
        if (updated != 1) throw new ReviewRejected(ReviewRejected.Reason.CONFLICT);
        if (audit.appendEvent(user, item, reportId, ordinal, reason) != 1) {
            throw new ReviewRejected(ReviewRejected.Reason.INVALID_OBSERVATION);
        }
        return item;
    }
}

final class ReviewRejected extends RuntimeException {
    enum Reason { MISSING, CONFLICT, INVALID_OBSERVATION }

    final Reason reason;

    ReviewRejected(Reason reason) {
        super(reason.name());
        this.reason = reason;
    }
}
