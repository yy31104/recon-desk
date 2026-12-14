package dev.recondesk;

enum InvestigationState {
    OPEN, CLAIMED, RESOLVED, ESCALATED
}

// The decision endpoint accepts only the two outcomes a reviewer can choose.
enum ReviewDecision {
    RESOLVED(InvestigationState.RESOLVED),
    ESCALATED(InvestigationState.ESCALATED);

    final InvestigationState target;

    ReviewDecision(InvestigationState target) {
        this.target = target;
    }
}
