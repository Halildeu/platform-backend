-- A picture put on a task to show what is to be done: the spot, the fault,
-- the drawing. It is the chat message the picture arrived in, as with the
-- evidence of a report; it is never evidence of finished work. Portable
-- between PostgreSQL and H2 (PostgreSQL mode).

CREATE TABLE task_guide_picture (
    id                   UUID PRIMARY KEY,
    org_id               UUID         NOT NULL,
    task_id              UUID         NOT NULL,
    added_by             UUID         NOT NULL,
    channel              VARCHAR(20)  NOT NULL,
    provider_message_id  VARCHAR(200) NOT NULL,
    mime_type            VARCHAR(100),
    note                 VARCHAR(200),
    created_at           TIMESTAMP WITH TIME ZONE NOT NULL,
    -- A message is on a task once. It may show more than one task: the same
    -- picture goes with a job handed to several people.
    CONSTRAINT task_guide_picture_once UNIQUE (task_id, channel, provider_message_id),
    CONSTRAINT task_guide_picture_task_same_org
        FOREIGN KEY (org_id, task_id) REFERENCES task (org_id, id),
    CONSTRAINT task_guide_picture_person_same_org
        FOREIGN KEY (org_id, added_by) REFERENCES person (org_id, id)
);

CREATE INDEX task_guide_picture_task_idx ON task_guide_picture (task_id, created_at);
