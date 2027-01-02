-- Word to a number that is not in the directory about the request it left:
-- that it was opened, taken up, solved. Such a message has a chat and no
-- person. Portable between PostgreSQL and H2 (PostgreSQL mode).

ALTER TABLE outbound_message ALTER COLUMN person_id DROP NOT NULL;
