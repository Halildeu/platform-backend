-- Showing a report's picture to the people who decide on it. Portable between
-- PostgreSQL and H2 (PostgreSQL mode).

-- An outgoing message may carry a picture that arrived in another message.
-- Only the address of that message is kept; the picture itself is asked from
-- the gateway at the moment of sending and is never stored here.
ALTER TABLE outbound_message ADD COLUMN relay_chat_id VARCHAR(100);
ALTER TABLE outbound_message ADD COLUMN relay_provider_message_id VARCHAR(200);
ALTER TABLE outbound_message ADD CONSTRAINT outbound_message_relay_whole
    CHECK ((relay_chat_id IS NULL) = (relay_provider_message_id IS NULL));
