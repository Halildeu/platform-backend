package com.example.siteops.domain;

/**
 * A command the rules refuse. The code is stable and meant to be mapped to a
 * message for the person; the text is for logs.
 */
public class TaskRuleViolation extends RuntimeException {

    public enum Code {
        /** The task is not in a state where this can be done. */
        WRONG_STATUS,
        /** This person is not the one allowed to do it. */
        NOT_ALLOWED,
        DUE_DATE_REQUIRED,
        DUE_DATE_IN_PAST,
        /** More time was granted, but the new date is not after the current one. */
        DUE_DATE_NOT_LATER,
        EVIDENCE_REQUIRED,
        REASON_REQUIRED,
        REASON_NOT_APPLICABLE,
        TARGET_REQUIRED,
        /** The task would go to the person who already holds it or who is handing it on. */
        TARGET_SAME_PERSON,
        /** Nobody above this person to hand the task to. */
        NO_SUPERIOR
    }

    private final Code code;

    public TaskRuleViolation(Code code, String message) {
        super(message);
        this.code = code;
    }

    public Code code() {
        return code;
    }
}
