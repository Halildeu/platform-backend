-- Answering by replying, and people who may add to the directory. Portable
-- between PostgreSQL and H2 (PostgreSQL mode).

-- A message that offers something or asks for something remembers what: the
-- start of the command a reply to it completes ("kabul 12", "is ver"). The
-- person then answers with only what is missing, by replying to that message.
ALTER TABLE outbound_message ADD COLUMN reply_prefix VARCHAR(200);

-- Who may add people to the organisation's directory from the chat.
ALTER TABLE person ADD COLUMN admin BOOLEAN DEFAULT FALSE NOT NULL;
