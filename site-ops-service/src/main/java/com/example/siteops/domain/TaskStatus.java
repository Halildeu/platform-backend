package com.example.siteops.domain;

/** Where a task stands. {@link #CLOSED} and {@link #CANCELLED} are final. */
public enum TaskStatus {
    /** Handed to someone who has not answered yet. */
    ASSIGNED,
    /** The holder committed to it and gave a date. */
    ACCEPTED,
    /** The holder declined; the assigner decides what happens next. */
    REJECTED,
    /** The holder could not do it and handed it up; a superior holds it now. */
    ESCALATED,
    /** The holder reported it finished, with evidence; waiting for review. */
    DONE_REPORTED,
    /** Review or closure sign-off sent it back for more work. */
    RETURNED,
    /** Reviewer is satisfied; waiting for the closure approver. */
    CLOSURE_PENDING,
    CLOSED,
    CANCELLED;

    public boolean isFinal() {
        return this == CLOSED || this == CANCELLED;
    }

    /** Open work the holder is expected to act on or finish. */
    public boolean isOpenForHolder() {
        return this == ASSIGNED || this == ACCEPTED || this == RETURNED || this == ESCALATED;
    }
}
