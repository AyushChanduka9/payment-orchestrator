-- Phase 1 baseline: proves the migration pipeline (Flyway container locally, CI step in the cloud).
-- Real money tables arrive in Phase 3.
CREATE TABLE app_meta (
    key        text        PRIMARY KEY,
    value      text        NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

INSERT INTO app_meta (key, value) VALUES ('schema_baseline', 'phase-1');
