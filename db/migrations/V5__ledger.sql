-- Phase 6: double-entry ledger.

-- What the gateway charged us for this attempt. NULL until the attempt succeeds.
ALTER TABLE payment_attempts ADD COLUMN fee_minor bigint CHECK (fee_minor >= 0);

-- One journal per money event. The unique key means an event can be booked only once, however many
-- times it is reported or retried.
CREATE TABLE ledger_journals (
    id         uuid        PRIMARY KEY,
    event      text        NOT NULL CHECK (event IN
                 ('capture', 'capture_fee', 'late_charge', 'late_charge_fee', 'late_charge_reversed',
                  'refund_requested', 'refund_succeeded', 'refund_failed')),
    ref_id     uuid        NOT NULL,                       -- the attempt, reversal or refund
    payment_id uuid        NOT NULL REFERENCES payments (id),
    currency   text        NOT NULL,                       -- one currency per journal, by construction
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (event, ref_id)
);
CREATE INDEX ledger_journals_payment ON ledger_journals (payment_id);

CREATE TABLE ledger_entries (
    journal_id   uuid   NOT NULL REFERENCES ledger_journals (id),
    line_no      integer NOT NULL,
    account      text   NOT NULL,
    side         text   NOT NULL CHECK (side IN ('debit', 'credit')),
    amount_minor bigint NOT NULL CHECK (amount_minor > 0),
    PRIMARY KEY (journal_id, line_no)
);
CREATE INDEX ledger_entries_account ON ledger_entries (account);

-- The database guards the books itself, so a bug in the code cannot corrupt them.

-- 1. A journal must balance when its transaction COMMITS (deferred: lines arrive one at a time).
CREATE FUNCTION ledger_check_balance() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    j       uuid := CASE TG_TABLE_NAME WHEN 'ledger_journals' THEN (to_jsonb(NEW) ->> 'id')::uuid
                                       ELSE (to_jsonb(NEW) ->> 'journal_id')::uuid END;
    lines   integer;
    balance numeric;
BEGIN
    SELECT count(*), coalesce(sum(CASE side WHEN 'debit' THEN amount_minor ELSE -amount_minor END), 0)
      INTO lines, balance FROM ledger_entries WHERE journal_id = j;
    IF lines < 2 OR balance <> 0 THEN
        RAISE EXCEPTION 'ledger journal % does not balance: % lines, off by %', j, lines, balance;
    END IF;
    RETURN NULL;
END $$;
-- On both tables: a journal with no lines at all must fail too.
CREATE CONSTRAINT TRIGGER ledger_journal_balances AFTER INSERT ON ledger_journals
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ledger_check_balance();
CREATE CONSTRAINT TRIGGER ledger_entries_balance AFTER INSERT ON ledger_entries
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ledger_check_balance();

-- 2. Lines are never edited or removed; a correction is a new journal.
CREATE FUNCTION ledger_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only: % refused', TG_TABLE_NAME, TG_OP;
END $$;
CREATE TRIGGER ledger_journals_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON ledger_journals
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_append_only();
CREATE TRIGGER ledger_entries_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON ledger_entries
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_append_only();
