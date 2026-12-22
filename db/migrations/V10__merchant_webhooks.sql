-- Phase 10: webhooks to merchants, and a database user that can do no more than the services need.

-- One row per event that a merchant should hear about. The outbox event's id is the primary key, so
-- an event that the queue delivers twice is still stored, and sent, as one webhook.
CREATE TABLE merchant_webhooks (
    event_id     uuid        PRIMARY KEY,
    merchant_id  uuid        NOT NULL REFERENCES merchants (id),
    payment_id   uuid        NOT NULL REFERENCES payments (id),
    event_type   text        NOT NULL,
    body         text        NOT NULL,       -- as text: every try sends, and signs, the same bytes
    state        text        NOT NULL DEFAULT 'pending' CHECK (state IN ('pending', 'delivered', 'dead')),
    tries        integer     NOT NULL DEFAULT 0,
    next_try_at  timestamptz NOT NULL DEFAULT now(),
    last_error   text,                       -- why the last try did not count
    created_at   timestamptz NOT NULL DEFAULT now(),
    delivered_at timestamptz
);
CREATE INDEX merchant_webhooks_due ON merchant_webhooks (next_try_at) WHERE state = 'pending';
CREATE INDEX merchant_webhooks_payment ON merchant_webhooks (payment_id);

-- The services connect as payorch_app. It owns nothing, so it cannot switch triggers off, drop a
-- constraint or rewrite the ledger, whatever a bug or an injected query tries. The password is set
-- outside the migrations: a migration is a public file.
DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'payorch_app') THEN
        CREATE ROLE payorch_app NOLOGIN;
    END IF;
END $$;
GRANT USAGE ON SCHEMA public TO payorch_app;
GRANT SELECT, INSERT, UPDATE ON
    payments, payment_attempts, idempotency_keys, inbound_webhook_events, outbox_events,
    routing_decisions, routing_settings, gateway_configs, reversals, refunds, settlement_files,
    recon_runs, recon_exceptions, merchant_webhooks TO payorch_app;
GRANT SELECT, INSERT ON ledger_journals, ledger_entries TO payorch_app;
GRANT SELECT ON merchants TO payorch_app;
GRANT DELETE ON idempotency_keys TO payorch_app;          -- an expired key may be used again
GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO payorch_app;
-- Deliberately no default privileges: a new table is invisible to the services until its own
-- migration says what they may do with it.
