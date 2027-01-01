-- Messaging channel plumbing: who a chat address belongs to, what came in,
-- what has to go out. Portable between PostgreSQL and H2 (PostgreSQL mode).
--
-- The task tables never learn about the channel. A message is first stored
-- here, then turned into task commands; replies are first stored here, then
-- sent. Either side can fail and be retried without losing or repeating work.

-- A chat address on a channel that we have matched to a person in the
-- directory. WhatsApp hides phone numbers behind opaque ids for most senders,
-- so the match is looked up once and remembered together with the phone it
-- was made from: if the person's number later changes, the memory is stale
-- and is not honoured.
CREATE TABLE channel_identity (
    id          UUID PRIMARY KEY,
    org_id      UUID         NOT NULL,
    person_id   UUID         NOT NULL,
    channel     VARCHAR(20)  NOT NULL,
    chat_id     VARCHAR(100) NOT NULL,
    phone       VARCHAR(20)  NOT NULL,
    created_at  TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT channel_identity_chat_unique UNIQUE (channel, chat_id),
    CONSTRAINT channel_identity_person_same_org
        FOREIGN KEY (org_id, person_id) REFERENCES person (org_id, id)
);

-- Everything received, exactly once per provider message id: the provider
-- re-delivers on timeouts and the unique key makes that harmless.
CREATE TABLE inbound_message (
    id                    UUID PRIMARY KEY,
    channel               VARCHAR(20)  NOT NULL,
    provider_message_id   VARCHAR(200) NOT NULL,
    chat_id               VARCHAR(100) NOT NULL,
    -- Filled when the sender is matched to a person.
    org_id                UUID,
    person_id             UUID,
    body                  TEXT,
    media_url             VARCHAR(1000),
    media_mime            VARCHAR(100),
    reply_to_provider_id  VARCHAR(200),
    sent_at               TIMESTAMP WITH TIME ZONE NOT NULL,
    received_at           TIMESTAMP WITH TIME ZONE NOT NULL,
    status                VARCHAR(20)  NOT NULL,
    attempts              INT          NOT NULL DEFAULT 0,
    next_attempt_at       TIMESTAMP WITH TIME ZONE NOT NULL,
    last_error            VARCHAR(500),
    handled_at            TIMESTAMP WITH TIME ZONE,
    CONSTRAINT inbound_message_provider_unique UNIQUE (channel, provider_message_id),
    CONSTRAINT inbound_message_status_known
        CHECK (status IN ('NEW', 'HANDLED', 'UNKNOWN_SENDER', 'FAILED')),
    CONSTRAINT inbound_message_handled_has_person
        CHECK (status <> 'HANDLED' OR (org_id IS NOT NULL AND person_id IS NOT NULL)),
    CONSTRAINT inbound_message_person_same_org
        FOREIGN KEY (org_id, person_id) REFERENCES person (org_id, id)
);

CREATE INDEX inbound_message_due_idx ON inbound_message (status, next_attempt_at);

-- Everything to be sent. dedupe_key names the reason a message exists
-- ("reply to inbound X, part 0"), so handling the same thing twice cannot
-- queue it twice.
CREATE TABLE outbound_message (
    id                    UUID PRIMARY KEY,
    org_id                UUID         NOT NULL,
    person_id             UUID         NOT NULL,
    channel               VARCHAR(20)  NOT NULL,
    chat_id               VARCHAR(100) NOT NULL,
    body                  TEXT         NOT NULL,
    reply_to_provider_id  VARCHAR(200),
    dedupe_key            VARCHAR(200) NOT NULL,
    status                VARCHAR(20)  NOT NULL,
    attempts              INT          NOT NULL DEFAULT 0,
    next_attempt_at       TIMESTAMP WITH TIME ZONE NOT NULL,
    last_error            VARCHAR(500),
    provider_message_id   VARCHAR(200),
    created_at            TIMESTAMP WITH TIME ZONE NOT NULL,
    sent_at               TIMESTAMP WITH TIME ZONE,
    CONSTRAINT outbound_message_dedupe_unique UNIQUE (dedupe_key),
    CONSTRAINT outbound_message_status_known CHECK (status IN ('PENDING', 'SENT', 'FAILED')),
    CONSTRAINT outbound_message_person_same_org
        FOREIGN KEY (org_id, person_id) REFERENCES person (org_id, id)
);

CREATE INDEX outbound_message_due_idx ON outbound_message (status, next_attempt_at);
