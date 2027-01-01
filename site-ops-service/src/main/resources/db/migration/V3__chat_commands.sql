-- Task commands over chat. Portable between PostgreSQL and H2 (PostgreSQL mode).

-- A message can carry a photo or a file even when the gateway did not hand
-- us the bytes. The message itself is then the evidence.
ALTER TABLE inbound_message ADD COLUMN has_media BOOLEAN DEFAULT FALSE NOT NULL;

-- Which task an outgoing message is about, so that a person answering that
-- message does not have to repeat the task number.
ALTER TABLE outbound_message ADD COLUMN task_id UUID;
ALTER TABLE outbound_message ADD CONSTRAINT outbound_message_task_same_org
    FOREIGN KEY (org_id, task_id) REFERENCES task (org_id, id);
CREATE INDEX outbound_message_provider_idx ON outbound_message (channel, provider_message_id);

-- Evidence that lives in the chat: the message a photo or file arrived in.
-- One message proves one report; it cannot be used again for another task.
CREATE TABLE task_message_evidence (
    id                   UUID PRIMARY KEY,
    org_id               UUID         NOT NULL,
    task_id              UUID         NOT NULL,
    event_id             UUID         NOT NULL,
    channel              VARCHAR(20)  NOT NULL,
    provider_message_id  VARCHAR(200) NOT NULL,
    mime_type            VARCHAR(100),
    created_at           TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT task_message_evidence_once UNIQUE (channel, provider_message_id),
    CONSTRAINT task_message_evidence_event_same_task
        FOREIGN KEY (org_id, task_id, event_id) REFERENCES task_event (org_id, task_id, id)
);

CREATE INDEX task_message_evidence_task_idx ON task_message_evidence (task_id);
