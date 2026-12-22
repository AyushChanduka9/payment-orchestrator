-- Phase 6: reconciliation-lite. What each gateway reported, each run, and every difference found.

CREATE TABLE settlement_files (
    id              uuid        PRIMARY KEY,
    gateway         text        NOT NULL,
    settlement_date date        NOT NULL,
    sha256          text        NOT NULL,
    row_count       integer     NOT NULL,
    content         text        NOT NULL,                  -- as received: the evidence
    received_at     timestamptz NOT NULL DEFAULT now(),
    UNIQUE (gateway, settlement_date, sha256)              -- loading the same file twice is a no-op
);

CREATE TABLE recon_runs (
    id              uuid        PRIMARY KEY,
    gateway         text        NOT NULL,
    settlement_date date        NOT NULL,
    file_id         uuid        NOT NULL REFERENCES settlement_files (id),
    checked_through timestamptz NOT NULL,                  -- newer movements were left for a later run
    open_exceptions integer     NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX recon_runs_day ON recon_runs (gateway, settlement_date, checked_through);

CREATE TABLE recon_exceptions (
    id              uuid        PRIMARY KEY,
    gateway         text        NOT NULL,
    settlement_date date        NOT NULL,
    exception_type  text        NOT NULL CHECK (exception_type IN
                      ('missing_in_engine', 'missing_at_gateway', 'amount_mismatch',
                       'fee_mismatch', 'status_mismatch')),
    subject         text        NOT NULL,                  -- e.g. charge:<id as the gateway wrote it>
    attempt_id      uuid        REFERENCES payment_attempts (id),   -- NULL if we know no such attempt
    details         jsonb       NOT NULL,
    first_seen_at   timestamptz NOT NULL DEFAULT now(),
    last_seen_at    timestamptz NOT NULL DEFAULT now(),
    resolved_at     timestamptz,                           -- set when a later run no longer finds it
    UNIQUE (gateway, settlement_date, exception_type, subject)
);
CREATE INDEX recon_exceptions_open ON recon_exceptions (first_seen_at) WHERE resolved_at IS NULL;

-- The job looks up what we booked on a given day.
CREATE INDEX attempts_completed ON payment_attempts (gateway, completed_at);
