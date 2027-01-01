package com.example.siteops.domain;

import java.util.EnumSet;
import java.util.Set;

/**
 * Catalogue of reasons. People pick one; nobody types a reason as free text.
 * Each code belongs to the situations it makes sense in.
 */
public enum ReasonCode {
    // Why the holder cannot do the task (decline or hand up).
    NO_TIME(Use.CANNOT_DO),
    NO_AUTHORITY(Use.CANNOT_DO),
    NO_MATERIAL_OR_EQUIPMENT(Use.CANNOT_DO),
    MISSING_INFORMATION(Use.CANNOT_DO),
    NOT_MY_SCOPE(Use.CANNOT_DO),
    NEEDS_SUPPORT(Use.CANNOT_DO),

    // Why a completion report was sent back.
    WORK_INCOMPLETE(Use.REWORK),
    QUALITY_NOT_ACCEPTABLE(Use.REWORK),
    EVIDENCE_INSUFFICIENT(Use.REWORK),
    WRONG_LOCATION(Use.REWORK),

    // Why a task was withdrawn.
    NO_LONGER_NEEDED(Use.CANCEL),
    DUPLICATE(Use.CANCEL),
    OPENED_BY_MISTAKE(Use.CANCEL);

    public enum Use { CANNOT_DO, REWORK, CANCEL }

    private final Use use;

    ReasonCode(Use use) {
        this.use = use;
    }

    public Use use() {
        return use;
    }

    public static Set<ReasonCode> forUse(Use use) {
        EnumSet<ReasonCode> codes = EnumSet.noneOf(ReasonCode.class);
        for (ReasonCode code : values()) {
            if (code.use == use) {
                codes.add(code);
            }
        }
        return codes;
    }
}
