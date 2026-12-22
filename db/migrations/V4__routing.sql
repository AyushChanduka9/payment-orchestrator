-- Phase 5: routing. What each gateway charges and supports, and why each attempt went where it did.

CREATE TABLE gateway_configs (
    gateway         text        NOT NULL,
    method          text        NOT NULL CHECK (method IN ('card', 'upi', 'netbanking')),
    enabled         boolean     NOT NULL DEFAULT true,
    priority        integer     NOT NULL CHECK (priority > 0),      -- lower is preferred
    currencies      text[]      NOT NULL DEFAULT '{INR}' CHECK (cardinality(currencies) > 0),
    fee_bps         integer     NOT NULL CHECK (fee_bps BETWEEN 0 AND 10000),
    fee_fixed_minor bigint      NOT NULL CHECK (fee_fixed_minor >= 0),
    updated_at      timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (gateway, method),
    UNIQUE (method, priority)                                       -- static order is never ambiguous
);

-- The three simulated gateways, with the simulator's default fees.
INSERT INTO gateway_configs (gateway, method, priority, fee_bps, fee_fixed_minor) VALUES
    ('alpha', 'card',       1, 200, 200),
    ('beta',  'card',       2, 190, 200),
    ('gamma', 'card',       3, 210, 200),
    ('alpha', 'upi',        1,  30,   0),
    ('beta',  'upi',        2,  25,   0),
    ('gamma', 'upi',        3,  35,   0),
    ('alpha', 'netbanking', 1, 150, 100),
    ('beta',  'netbanking', 2, 140, 100),
    ('gamma', 'netbanking', 3, 160, 100);

CREATE TABLE routing_decisions (
    attempt_id      uuid        PRIMARY KEY REFERENCES payment_attempts (id),   -- one per attempt
    strategy        text        NOT NULL CHECK (strategy IN ('static', 'success_rate', 'cost_aware')),
    gateway         text        NOT NULL,
    reason          text        NOT NULL,
    exploration     boolean     NOT NULL,
    stats_available boolean     NOT NULL,
    candidates      jsonb       NOT NULL CHECK (jsonb_typeof(candidates) = 'array'),
    created_at      timestamptz NOT NULL
);
