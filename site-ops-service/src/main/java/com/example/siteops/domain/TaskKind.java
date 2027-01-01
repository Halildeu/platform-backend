package com.example.siteops.domain;

/** Record type. Kept separate so each one can be listed and reported on its own. */
public enum TaskKind {
    TASK,
    /** Nonconformance report (ISO 9001). */
    NCR,
    OBSERVATION
}
