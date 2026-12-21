-- Phase 4: unknown-outcome resolution, failover housekeeping, late-success reversals.

-- When a payment enters 'resolving', it gets a deadline. Past it, it goes to needs_review.
ALTER TABLE payments ADD COLUMN resolve_deadline timestamptz;

-- An 'unknown' attempt is polled by the worker with exponential backoff and full jitter.
ALTER TABLE payment_attempts
    ADD COLUMN next_check_at timestamptz,
    ADD COLUMN check_count   integer NOT NULL DEFAULT 0;
CREATE INDEX attempts_due_for_check ON payment_attempts (next_check_at) WHERE state = 'unknown';

-- Payments that stopped moving (a process died mid-flight) are found by the worker's sweeper.
CREATE INDEX payments_in_flight ON payments (updated_at)
    WHERE state IN ('created', 'routing', 'attempt_pending');
CREATE INDEX payments_resolving ON payments (resolve_deadline) WHERE state = 'resolving';

-- A charge that must be undone because the payment was already captured elsewhere (a double
-- charge) or had already failed (a late success). One reversal per late charge.
CREATE TABLE reversals (
    id            uuid        PRIMARY KEY,                 -- also the gateway idempotency key
    payment_id    uuid        NOT NULL REFERENCES payments (id),
    attempt_id    uuid        NOT NULL UNIQUE REFERENCES payment_attempts (id),
    gateway       text        NOT NULL,
    reason        text        NOT NULL CHECK (reason IN ('double_charge', 'late_success')),
    amount_minor  bigint      NOT NULL CHECK (amount_minor > 0),
    kind          text        NOT NULL DEFAULT 'void' CHECK (kind IN ('void', 'refund')),
    state         text        NOT NULL DEFAULT 'pending' CHECK (state IN ('pending', 'done', 'needs_review')),
    tries         integer     NOT NULL DEFAULT 0,
    next_try_at   timestamptz NOT NULL,
    last_error    text,
    created_at    timestamptz NOT NULL,
    updated_at    timestamptz NOT NULL,
    completed_at  timestamptz
);
CREATE INDEX reversals_due ON reversals (next_try_at) WHERE state = 'pending';
