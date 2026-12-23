-- Phase 12: how long a gateway's "not charged" must stand before we believe it (D-079).

-- One row per attempt that a gateway said it did not charge: what we decided about it, and whether
-- the gateway kept its word. This is also what the engine learns from.
CREATE TABLE gateway_refusals (
    attempt_id       uuid        PRIMARY KEY REFERENCES payment_attempts (id),
    gateway          text        NOT NULL,
    kind             text        NOT NULL CHECK (kind IN ('refused', 'not_found')),
    said_no_at       timestamptz NOT NULL,

    -- The decision, with the evidence as it was at that moment.
    wait_seconds     integer     NOT NULL CHECK (wait_seconds >= 0),
    wait_reason      text        NOT NULL CHECK (wait_reason IN
                       ('proven', 'too_little_evidence', 'too_risky', 'fixed')),
    seen_refusals    bigint      NOT NULL,
    seen_missed      bigint      NOT NULL,
    risk_bound       double precision NOT NULL,
    risk_limit       double precision NOT NULL,
    believed_at      timestamptz,             -- when the payment was allowed to go elsewhere

    -- The next question to the gateway, as seconds after said_no_at. While we wait, the status
    -- resolver asks (payment_attempts.next_check_at); after that, the follow-up job.
    next_question    integer,
    next_check_at    timestamptz,

    -- How it ended: still "no" at the last question, or charged after all.
    stayed_no_at     timestamptz,
    charged_at       timestamptz,
    charged_question integer,                 -- the first question that could show the charge
    CHECK (stayed_no_at IS NULL OR charged_at IS NULL),
    CHECK ((charged_at IS NULL) = (charged_question IS NULL))
);
CREATE INDEX gateway_refusals_due ON gateway_refusals (next_check_at) WHERE next_check_at IS NOT NULL;
CREATE INDEX gateway_refusals_evidence ON gateway_refusals (gateway, kind, said_no_at);

-- A gateway that suddenly behaves differently starts from zero: older refusals no longer count.
CREATE TABLE gateway_evidence_since (
    gateway text        NOT NULL,
    kind    text        NOT NULL,
    since   timestamptz NOT NULL,
    PRIMARY KEY (gateway, kind)
);

-- How many of its failovers a merchant accepts as double charges at most (0.005 = 1 in 200).
-- NULL: the engine's default.
ALTER TABLE merchants ADD COLUMN failover_risk_limit double precision
    CHECK (failover_risk_limit > 0 AND failover_risk_limit < 1);

GRANT SELECT, INSERT, UPDATE ON gateway_refusals, gateway_evidence_since TO payorch_app;
