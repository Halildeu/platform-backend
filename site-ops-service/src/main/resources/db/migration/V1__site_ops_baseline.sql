-- site-ops-service baseline.
--
-- Portable between PostgreSQL (runtime) and H2 in PostgreSQL mode (tests):
-- no partial indexes, no jsonb, no RETURNING-dependent defaults.
--
-- Every row carries org_id. Queries always filter on it; the service never
-- reads a row by id alone.

CREATE TABLE person (
    id           UUID PRIMARY KEY,
    org_id       UUID         NOT NULL,
    full_name    VARCHAR(200) NOT NULL,
    -- E.164 without the leading '+', digits only (e.g. 905321234567).
    phone        VARCHAR(20)  NOT NULL,
    -- The person an unfinished task is handed up to. NULL at the top of the chain.
    manager_id   UUID REFERENCES person (id),
    active       BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at   TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT person_phone_digits CHECK (phone NOT LIKE '%+%' AND phone NOT LIKE '% %'),
    CONSTRAINT person_not_own_manager CHECK (manager_id IS NULL OR manager_id <> id),
    CONSTRAINT person_org_phone_unique UNIQUE (org_id, phone)
);

CREATE INDEX person_org_manager_idx ON person (org_id, manager_id);

-- Human-facing task numbers ("İş 127") are per organisation and gap-free enough
-- to read aloud. One counter row per organisation, advanced under a row lock.
CREATE TABLE task_ref_counter (
    org_id   UUID PRIMARY KEY,
    last_no  BIGINT NOT NULL,
    CONSTRAINT task_ref_counter_positive CHECK (last_no >= 0)
);

CREATE TABLE task (
    id                   UUID PRIMARY KEY,
    org_id               UUID         NOT NULL,
    ref_no               BIGINT       NOT NULL,
    kind                 VARCHAR(20)  NOT NULL,
    title                VARCHAR(300) NOT NULL,
    description          TEXT,
    status               VARCHAR(30)  NOT NULL,
    -- Who assigned the task; also the person who reviews the completion report.
    assigner_id          UUID         NOT NULL REFERENCES person (id),
    -- Who currently holds the task.
    assignee_id          UUID         NOT NULL REFERENCES person (id),
    -- Optional second sign-off after the reviewer is satisfied.
    closure_approver_id  UUID REFERENCES person (id),
    -- Set while a superior holds an escalated task: the person it came from.
    escalated_from_id    UUID REFERENCES person (id),
    due_date             DATE,
    version              BIGINT       NOT NULL,
    created_at           TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at           TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT task_org_ref_unique UNIQUE (org_id, ref_no),
    CONSTRAINT task_kind_known CHECK (kind IN ('TASK', 'NCR', 'OBSERVATION')),
    CONSTRAINT task_status_known CHECK (status IN (
        'ASSIGNED', 'ACCEPTED', 'REJECTED', 'ESCALATED', 'DONE_REPORTED',
        'RETURNED', 'CLOSURE_PENDING', 'CLOSED', 'CANCELLED')),
    -- A task somebody has committed to always has a date.
    CONSTRAINT task_accepted_has_due CHECK (status <> 'ACCEPTED' OR due_date IS NOT NULL),
    CONSTRAINT task_escalated_has_origin CHECK (status <> 'ESCALATED' OR escalated_from_id IS NOT NULL)
);

CREATE INDEX task_org_assignee_status_idx ON task (org_id, assignee_id, status);
CREATE INDEX task_org_assigner_status_idx ON task (org_id, assigner_id, status);
CREATE INDEX task_org_status_due_idx ON task (org_id, status, due_date);

-- Append-only history. Nothing updates or deletes a row here.
CREATE TABLE task_event (
    id           UUID PRIMARY KEY,
    org_id       UUID        NOT NULL,
    task_id      UUID        NOT NULL REFERENCES task (id),
    event_type   VARCHAR(30) NOT NULL,
    actor_id     UUID        NOT NULL REFERENCES person (id),
    from_status  VARCHAR(30),
    to_status    VARCHAR(30) NOT NULL,
    -- Catalogue code, never free text (see ReasonCode).
    reason_code  VARCHAR(40),
    -- Person the task moved to, when the event moves it.
    target_id    UUID REFERENCES person (id),
    due_date     DATE,
    note         VARCHAR(500),
    created_at   TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX task_event_task_idx ON task_event (task_id, created_at);

-- Completion evidence. The bytes live in object storage under our control;
-- the messaging channel's copy is never the archive.
CREATE TABLE task_evidence (
    id           UUID PRIMARY KEY,
    org_id       UUID         NOT NULL,
    task_id      UUID         NOT NULL REFERENCES task (id),
    event_id     UUID         NOT NULL REFERENCES task_event (id),
    object_key   VARCHAR(500) NOT NULL,
    sha256       VARCHAR(64)  NOT NULL,
    mime_type    VARCHAR(100) NOT NULL,
    size_bytes   BIGINT       NOT NULL,
    created_at   TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT task_evidence_size_positive CHECK (size_bytes > 0),
    CONSTRAINT task_evidence_sha_length CHECK (LENGTH(sha256) = 64)
);

CREATE INDEX task_evidence_task_idx ON task_evidence (task_id);
