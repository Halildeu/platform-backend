-- CM-040 / platform-backend#1206 — persistent progress for the initial-inventory sweeper.
--
-- One row per scheduler. It holds only a key-ordered cursor (a device id), a run
-- lease (token + expiry) and the cluster-wide next-run time; no tenant, inventory
-- or personal content. Only the sweeper reads and writes it, each time with a
-- single conditional UPDATE evaluated against clock_timestamp():
--   claim  : next_run_at <= now AND (no lease OR lease expired)  -> take lease
--   owns   : lease_token = token AND lease_until > now + margin  -> may start work
--   finish : lease_token = token AND lease_until > now           -> cursor + next_run_at
-- No foreign key on cursor_id: a deleted device must not break the keyset walk.
-- V83 is taken by an open PR (#1204); keep the numbering in step with what each
-- environment has already applied (Flyway outOfOrder is off).

CREATE TABLE endpoint_scheduler_checkpoints (
    name         VARCHAR(64)  PRIMARY KEY,
    cursor_id    UUID,
    lease_token  UUID,
    lease_until  TIMESTAMPTZ,
    next_run_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT chk_endpoint_scheduler_checkpoints_lease
        CHECK ((lease_token IS NULL) = (lease_until IS NULL))
);

INSERT INTO endpoint_scheduler_checkpoints (name)
VALUES ('auto-initial-inventory')
ON CONFLICT (name) DO NOTHING;
