# Phase 8 plan: hardening

Approved in advance by the owner ("plan, approve and complete all the upcoming phases").

**Exit (from the spec):** all seven chaos tests pass and the invariant checker reports zero violations.

## 1. Invariant checker
- `db/checks/invariants.sql`: the invariants `ledger.sql` does not cover. Same contract: every row returned is a violation.
  At most one kept capture; nothing past its deadline without review; refunds within the capture; no unknown attempt that nobody is watching; no payment that stopped moving.
- `InvariantChecker` (libs/engine) runs both files. The worker runs it every minute, logs violations and exposes `invariant_violations`; `GET /internal/invariants` runs it on demand.
- `scripts/check-invariants.py` adds what the engine cannot know alone: the simulator's ground truth. Every live script and benchmark ends with it.
- After every integration test class the same check runs on the test database.
- Proof that it works: break the data on purpose, one invariant at a time, and see each one reported.

## 2. Property-based test
Random gateway answers, crashes before and after the charge, late, duplicated and reordered webhooks, refunds and parallel workers, against real Postgres and the real driver, resolver, sweeper and executors. A fake gateway keeps the truth. At the end: no violations, and what each customer paid equals what we booked.
Proof that it works: plant known bugs (failover on unknown, forgotten reversal) and see it fail.

## 3. Remaining chaos tests
- Test 1: `docker kill` the API mid-attempt, restart, clients retry with the same key.
- Test 2: `docker kill` the worker repeatedly under load; every outbox event reaches the stream, and repeats carry the same event id.
- A crash between claiming the idempotency key and the first routing step (integration test: too narrow a window to hit with a kill).

## 4. Order
Checker tests (red), checker; property test; crash test; chaos scripts; wire in; docs; full check; commit.
