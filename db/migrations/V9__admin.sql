-- Settings an operator changed at runtime. No row: the service's own configuration applies.
CREATE TABLE routing_settings (
    only_row   boolean     PRIMARY KEY DEFAULT true CHECK (only_row),
    strategy   text        NOT NULL CHECK (strategy IN ('static', 'success_rate', 'cost_aware')),
    updated_at timestamptz NOT NULL DEFAULT now()
);

-- Which attempt a webhook was about, so a payment can show the webhooks it received.
ALTER TABLE inbound_webhook_events ADD COLUMN attempt_id uuid REFERENCES payment_attempts (id);
CREATE INDEX inbound_webhook_events_attempt ON inbound_webhook_events (attempt_id);

-- Support looks payments up by the merchant's own reference, and lists the latest per state.
-- (payment ids are UUIDv7, so the primary key already is "latest first".)
CREATE INDEX payments_customer_ref ON payments (customer_ref);
CREATE INDEX payments_needs_review ON payments (id) WHERE state = 'needs_review';
