-- Phase 6: merchant refunds.

-- Money already promised back: pending, succeeded and needs_review refunds. A refund reserves its
-- amount here BEFORE the gateway is called, and the CHECK makes over-refunding impossible.
ALTER TABLE payments
    ADD COLUMN refund_reserved_minor bigint NOT NULL DEFAULT 0,
    ADD CONSTRAINT refunds_never_exceed_capture
        CHECK (refund_reserved_minor BETWEEN 0 AND amount_minor);

CREATE TABLE refunds (
    id           uuid        PRIMARY KEY,                  -- also the gateway idempotency key
    payment_id   uuid        NOT NULL REFERENCES payments (id),
    attempt_id   uuid        NOT NULL REFERENCES payment_attempts (id),
    gateway      text        NOT NULL,
    amount_minor bigint      NOT NULL CHECK (amount_minor > 0),
    state        text        NOT NULL DEFAULT 'pending'
                   CHECK (state IN ('pending', 'succeeded', 'failed', 'needs_review')),
    gateway_ref  text,
    failure_code text,
    tries        integer     NOT NULL DEFAULT 0,
    next_try_at  timestamptz NOT NULL,
    created_at   timestamptz NOT NULL,
    updated_at   timestamptz NOT NULL,
    completed_at timestamptz
);
CREATE INDEX refunds_payment ON refunds (payment_id);
CREATE INDEX refunds_due ON refunds (next_try_at) WHERE state = 'pending';
