-- The number as a help desk: somebody reports a problem or asks for something,
-- an admin hands it to a person in the directory with a date. Portable between
-- PostgreSQL and H2 (PostgreSQL mode).

CREATE TABLE support_request_ref_counter (
    org_id   UUID PRIMARY KEY,
    last_no  BIGINT NOT NULL,
    CONSTRAINT support_request_ref_counter_positive CHECK (last_no >= 0)
);

CREATE TABLE support_request (
    id                   UUID PRIMARY KEY,
    org_id               UUID         NOT NULL,
    ref_no               BIGINT       NOT NULL,
    -- Null when the request came from a number that is not in the directory.
    requester_person_id  UUID,
    requester_chat_id    VARCHAR(100) NOT NULL,
    -- Who asked, as shown to whoever handles it: a name, or the number.
    requester_label      VARCHAR(120) NOT NULL,
    body                 TEXT         NOT NULL,
    status               VARCHAR(20)  NOT NULL,
    -- The task it became.
    task_id              UUID,
    decided_by           UUID,
    created_at           TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at           TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT support_request_org_ref_unique UNIQUE (org_id, ref_no),
    CONSTRAINT support_request_status_known CHECK (status IN ('OPEN', 'ASSIGNED', 'DISMISSED')),
    CONSTRAINT support_request_assigned_has_task CHECK (status <> 'ASSIGNED' OR task_id IS NOT NULL),
    CONSTRAINT support_request_decided_has_decider CHECK (status = 'OPEN' OR decided_by IS NOT NULL),
    CONSTRAINT support_request_requester_same_org
        FOREIGN KEY (org_id, requester_person_id) REFERENCES person (org_id, id),
    CONSTRAINT support_request_decider_same_org
        FOREIGN KEY (org_id, decided_by) REFERENCES person (org_id, id),
    CONSTRAINT support_request_task_same_org
        FOREIGN KEY (org_id, task_id) REFERENCES task (org_id, id)
);

CREATE INDEX support_request_org_status_idx ON support_request (org_id, status, ref_no);
CREATE INDEX support_request_org_chat_idx ON support_request (org_id, requester_chat_id, status);
CREATE INDEX support_request_org_task_idx ON support_request (org_id, task_id);
