-- A task opened for the sake of another one: the purchase a job waits for,
-- the preparation before it. It is a task of its own, with its own holder,
-- date and evidence; the link only says which job it serves. Portable
-- between PostgreSQL and H2 (PostgreSQL mode).

ALTER TABLE task ADD COLUMN parent_id UUID;
ALTER TABLE task ADD CONSTRAINT task_parent_same_org
    FOREIGN KEY (org_id, parent_id) REFERENCES task (org_id, id);
ALTER TABLE task ADD CONSTRAINT task_parent_not_itself CHECK (parent_id IS NULL OR parent_id <> id);
CREATE INDEX task_parent_idx ON task (parent_id);
