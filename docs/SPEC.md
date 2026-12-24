# Payment orchestration engine: project spec

Dec 20, 2026 · Ayush

## Overview

This project is a payment orchestration engine. A merchant sends one payment request, and the engine routes it to whichever of several payment gateways is most likely to succeed, fails over safely when a gateway degrades, and never charges a customer twice.

It is the top project on a backend + cloud resume. Its value is in the hard parts: idempotency across providers, resolving unknown outcomes after timeouts, adaptive routing from live metrics, and proving correctness under failure.

### Problem

Merchants connect to several gateways because any one of them degrades: success rates drop for a payment method, a bank goes down, latency spikes. Static routing keeps sending traffic to a failing gateway. Naive retries on a second gateway can double charge, because a timeout does not mean the first charge failed.

### Goals

- Route each payment to the gateway with the best expected outcome, using live success rates per gateway, payment method and bank.
- Fail over to another gateway only when the first attempt is confirmed not charged.
- Detect and automatically reverse any double charge that still slips through (a late success after failover).
- Explain every routing decision: candidates, scores and the reason for the choice.
- Prove correctness with invariant checks, chaos tests and reproducible benchmarks.
- Run on AWS, deployed with Terraform and a CI/CD pipeline.

### Non-goals

- No real payment providers, real money or real card data. All gateways are simulated.
- No PCI-DSS compliance, card vaulting or 3-D Secure.
- No multi-region deployment.
- No merchant onboarding, KYC or billing for the engine itself.
- No full reconciliation product; a reconciliation-lite job covers the core check.

## Tech stack and repo structure

The core services, the payments API and the worker, are Java 21 with Spring Boot 3: the standard stack in banks and payment companies. The gateway simulator and the dashboard stay in TypeScript, because they are tooling around the core, not part of it. Postgres is the source of truth, and Redis holds fast routing stats and locks.

| Layer | Choice | Why |
| --- | --- | --- |
| Core language | Java 21 (LTS) | Industry standard in fintech; virtual threads handle many slow gateway calls cheaply |
| Framework | Spring Boot 3 (Spring Web MVC) | Mature and widely used in payments; dependency injection, validation, configuration |
| Data access | JdbcTemplate or jOOQ, with explicit SQL | Row locks and conditional state updates stay visible in code; no JPA dirty checking on money state |
| Migrations | Flyway | Versioned SQL schema |
| Resilience | Resilience4j | Circuit breakers, time limiters and retry with jitter; failover-after-confirmation stays custom |
| Validation | Jakarta Bean Validation | Request and config validation |
| Outbound HTTP | Spring RestClient on virtual threads | Explicit connect and read timeouts on every gateway call |
| Database | PostgreSQL 16 | Source of truth; row locks, conditional updates, transactions |
| Fast state | Redis 7 (Lettuce client) | Sliding-window routing stats, breaker state, short locks |
| Queue | Redis Streams locally, Amazon SQS in the cloud (AWS SDK, D-067), behind one interface | Outbox delivery to the merchant-webhook consumer; status resolution and webhook retries are Postgres rows with a due time |
| Simulator | TypeScript with Fastify | Separate service in another language, which keeps the gateway adapter contract honest |
| Dashboard | Next.js (TypeScript) | Gateway health, payment explorer, scenario control |
| Observability | Micrometer with Prometheus, OpenTelemetry Java agent, Grafana, JSON logs (Logback) | Traces across services, metrics, searchable logs |
| Tests | JUnit 5, jqwik (property tests), Testcontainers, WireMock; Vitest for the simulator | Unit, property and integration tests against real Postgres and Redis |
| Build | Gradle (Kotlin DSL) multi-module; pnpm for the TypeScript apps | One build per language |
| Load tests | k6 | Throughput and latency benchmarks |
| Infrastructure | Terraform on AWS, Docker, GitHub Actions | Reproducible deploys and CI/CD |

### Repo layout

```
payment_orchestration/
  services/
    payments-api/        # Spring Boot: public API, router, attempt executor
    payments-worker/     # Spring Boot: outbox publisher, status resolver, webhook dispatcher, reconciliation job
  libs/                  # Gradle modules shared by both services
    core/                # domain model, state machine, money types, errors (plain Java, no Spring)
    routing/             # strategies, scoring, decision records (plain Java)
    gateway-adapters/    # one adapter per simulated gateway, common interface
    queue/               # queue interface + Redis Streams and SQS implementations
    observability/       # tracing, metrics, logging setup
  simulator/             # TypeScript (Fastify) gateway simulator with scenario control
  dashboard/             # Next.js dashboard
  db/migrations/         # Flyway SQL migrations
  infra/terraform/       # AWS: network, ECS, RDS, Redis, SQS, ALB, monitoring
  tests/
    chaos/               # cross-service chaos tests
    invariants/          # invariant checker against simulator ground truth
  bench/                 # k6 scripts, replay scenarios, results
  docs/
    SPEC.md              # this document
    ARCHITECTURE.md
    DECISIONS.md         # decision log, one entry per significant choice
    RESULTS.md           # measured benchmark results and methodology
    learn/               # plain-language explainers written per phase
  settings.gradle.kts
  docker-compose.yml
  Makefile               # make up, make test, make bench, make deploy, make down
```

Unit and integration tests live inside each Gradle module. Every service runs locally with `docker compose up`.

## System architecture

The API service makes every routing and charging decision synchronously; the worker finishes everything that can happen later.

```
Merchant ──requests──▶ API service (idempotency, state machine, router, attempt executor)
                          │  ├──calls──────────▶ Gateway simulator (Alpha, Beta, Gamma)
                          │  ◀──events/webhooks─┘
                          ├──writes──▶ PostgreSQL (payments, attempts, ledger, idempotency keys, outbox)
                          └──reads stats──▶ Redis (routing stats per bucket, breaker state, short locks)

PostgreSQL ──outbox rows──▶ Worker
Queue (SQS in cloud / Redis Streams locally, with DLQs) ◀──publish, consume──▶ Worker
Worker ──status checks, settlement files──▶ Gateway simulator

Worker jobs:
  - Outbox publisher   : outbox table → queue, at least once
  - Status resolver    : polls attempts in `unknown`, backoff with jitter
  - Merchant webhooks  : signed, retried, `dead` after 15 tries (D-068)
  - Reconciliation     : daily settlement CSV vs attempts

All services ──metrics, traces, logs──▶ Observability (OpenTelemetry, Prometheus, Grafana, Next.js dashboard)
```

Postgres holds all money state. Redis only speeds up routing and breaker checks, so losing it slows the system down but never corrupts a payment.

## Payment state machine and data model

A payment moves through eight states, and every transition is a guarded conditional update, so late or duplicate events can never move it backwards.

```
created          ──accepted──────────────▶ routing
routing          ──gateway chosen────────▶ attempt_pending
routing          ──no gateway left───────▶ failed
attempt_pending  ──success───────────────▶ captured
attempt_pending  ──hard decline──────────▶ failed
attempt_pending  ──soft failure──────────▶ routing        (fail over to next candidate)
attempt_pending  ──timeout / 5xx─────────▶ resolving
resolving        ──confirmed charged─────▶ captured
resolving        ──confirmed not charged─▶ routing        (only now may it fail over)
resolving        ──deadline passed───────▶ needs_review   (never auto-failed-over)
captured         ──refund────────────────▶ refunded
```

The `resolving` state is the core safety rule: an unknown outcome is investigated, never retried blindly. Attempts carry their own states (`pending`, `succeeded`, `declined`, `failed`, `unknown`, `reversed`) underneath the payment.

### Data model

| Table | Holds | Key constraints |
| --- | --- | --- |
| `merchants` | id, name, API key hash, webhook URL, webhook signing secret | unique API key hash |
| `payments` | id, merchant id, amount (minor units), currency, method, instrument, state, version, captured attempt id, timestamps | state changes only by conditional update on state and version |
| `payment_attempts` | id (also the gateway idempotency key), payment id, gateway, attempt number, state, gateway reference, failure class, timestamps | unique (payment id, attempt number); partial unique index allows at most one `pending` or `unknown` attempt per payment |
| `idempotency_keys` | merchant id, key, request hash, status, stored response, expiry | unique (merchant id, key) |
| `routing_decisions` | attempt id, strategy, candidates with scores and stats snapshot, chosen gateway, reason, exploration flag, whether stats were available | one row per attempt, written in the attempt's transaction |
| `gateway_configs` | gateway, method, currencies, fee schedule, enabled flag, static priority | one row per gateway and method; unique priority per method; edited by admin; cached in memory for 5 s |
| `refunds` | id (also the gateway idempotency key), payment id, attempt id, gateway, amount, state (`pending`, `succeeded`, `failed`, `needs_review`), gateway reference, retry schedule | refund total never exceeds the captured amount: `payments.refund_reserved_minor` has a CHECK |
| `ledger_journals` | id, event, reference id (attempt, refund or reversal), payment id, currency, created at | unique (event, reference id): each money event is booked once |
| `ledger_entries` | journal id, line number, account, debit or credit, amount | append-only; every journal balances at commit; both enforced by triggers |
| `inbound_webhook_events` | gateway, event id, event type, raw payload, received at, processed at, result | unique (gateway, event id). Only events with a valid signature are stored (D-028), so there is no `signature_valid` column |
| `outbox_events` | id, aggregate id, event type, payload, published at | written in the same transaction as the state change |
| `settlement_files` | gateway, date, SHA-256, content as received | unique (gateway, date, checksum) |
| `recon_runs` | gateway, date, file, checked-through time, open exceptions | one row per run |
| `recon_exceptions` | gateway, settlement date, attempt id, exception type, subject, details, first and last seen, resolved at | one row per difference found, however often the job runs |
| `gateway_refusals` | attempt id, kind of "no", wait and its reason, the evidence used, next question, how it ended | one row per refused attempt; either stayed "no" or charged after all, never both |
| `gateway_evidence_since` | gateway, kind, time | one row per gateway and kind; older refusals no longer count |
| `routing_settings` | strategy chosen by an operator | at most one row; none means the configured default |

## Public API contracts

Every write endpoint requires an `Idempotency-Key` header, and every amount is an integer in minor units (paise for INR). Responses use one error format: `{"error": {"code", "message", "details"}}`.

| Method and path | Purpose | Notes |
| --- | --- | --- |
| `POST /v1/payments` | Create a payment and start routing | Body: `amount_minor`, `currency`, `method` (card, upi, netbanking), `instrument` (simulated card BIN or UPI handle or bank code), `customer_ref`, `metadata`. Returns the payment with its current state |
| `GET /v1/payments/{id}` | Read a payment and its attempts | Includes the attempt timeline |
| `GET /v1/payments/{id}/decision` | Explain the routing decisions | Candidates, scores, chosen gateway and reason, per attempt |
| `POST /v1/payments/{id}/refunds` | Refund a captured payment, fully or partly | Body: `amount_minor`. Returns `202` with a `pending` refund; the worker carries it out and `GET /v1/payments/{id}` shows the result. Idempotent; refund total can never exceed the captured amount (`422 refund_exceeds_captured`); only a captured payment qualifies (`409 payment_not_refundable`) |
| `POST /v1/gateways/{gateway}/webhooks` | Receive gateway events | HMAC signature verified; deduplicated by event id |
| `GET /v1/routing/stats` | Live stats per gateway, method and bank | Admin only. Success rate, sample counts, breaker state, fees. Latency is in the metrics |
| `PUT /v1/routing/strategy` | Switch routing strategy | Admin only. `static`, `success_rate`, `cost_aware`; stored in Postgres, live on every instance within 5 s |
| `PUT /v1/gateways/{gateway}` | Enable, disable or set fees for a gateway | Admin only. Refuses to switch off the last enabled gateway of a method (`409 last_enabled_gateway`) |
| `GET /internal/payments`, `GET /internal/payments/{id}`, `GET /internal/exceptions` | Search, one payment's whole story, and what needs a person | Admin only, read-only; used by the dashboard |

Authentication: a merchant API key in the `Authorization` header, and a separate admin key (`X-Admin-Key`) for admin routes. Keep it simple; auth is not the focus.

### Idempotency semantics

- Same key and same request body: return the original response, without doing the work again.
- Same key and a different body: reject with `422 idempotency_key_reused`.
- Same key while the first request is still in flight: reject with `409 request_in_progress`.
- Keys are scoped per merchant and kept for 24 hours. An expired key counts as absent.
- A request that fails validation (400) does not consume its key.
- Replays carry an `Idempotent-Replayed: true` header and the stored response body byte for byte. "Same body" means the same JSON after sorting keys, so whitespace and field order do not matter.
- A key row has a **lease** (`locked_until`, 30 s). If the worker that owns an `in_progress` key dies, a retry after the lease expires takes the key over by compare-and-set and continues the same payment. If that payment was mid-attempt, it moves to `resolving` and the gateway is **not** called again (D-012, D-026).

### Sync versus async

`POST /v1/payments` returns once the first attempt reaches a definite result or a 10-second budget runs out. If the budget runs out, it returns the payment in its current state (for example `resolving`), and the merchant gets the final state by webhook or by polling `GET /v1/payments/{id}`.

## Routing engine

The router picks a gateway in two steps: filter to eligible gateways, then score them with the active strategy. Every decision is stored so it can be explained and replayed.

### Step 1: eligibility filter

A gateway is a candidate only if all of these hold:

- it supports the payment’s method and currency;
- it is enabled by the admin;
- its circuit breaker for this method is not open;
- it has not already been tried for this payment.

### Step 2: scoring strategies

1. **Static.** A fixed priority list per method. This is the baseline every benchmark compares against.
2. **Success rate.** Pick the gateway with the best recent success rate for the bucket (gateway × method × bank or card network). Stats come from a sliding window in Redis: the last 60 seconds or last 500 attempts, whichever is smaller (D-040). Gateways within 3 percentage points of the best count as tied, and static priority decides between them (D-041).
3. **Cost aware.** Score each gateway by expected value, so a slightly less reliable but much cheaper gateway can win on small payments:

```latex
EV = \hat{p} \cdot (A - f) - (1 - \hat{p}) \cdot c_{fail}
```

Here p̂ is the estimated success probability for the bucket, A the amount, f the gateway fee for this amount and method, and c\_fail the cost of a failed attempt (retry latency and customer drop-off, a configurable constant; the default of ₹5 is an assumption, not a measurement). p̂ leaves out hard declines, like all routing stats; counting them would make the cheap gateway win only on tiny payments (D-042).

### Exploration

A gateway that gets no traffic can never prove it has recovered. Use Thompson sampling: model each bucket’s success rate as a Beta distribution from recent successes and failures, sample from it, and score with the sample. Cap exploration traffic at 5% of decisions, counted per service instance, so it cannot hurt overall success rate. Buckets with fewer than 20 results fall back to the gateway-and-method level. Every bucket starts from an optimistic prior (98%, worth 20 results), so a gateway whose bad results have expired gets another chance.

A half-open breaker's probe takes precedence over scores and is recorded as exploration; otherwise a recovering gateway would never be tested (D-043). Failover attempts never explore or probe unless nothing else is left.

### Hard versus soft failures

Routing stats must only learn from failures that are the gateway’s fault. A hard decline (insufficient funds, invalid card, risk block) is the customer’s problem and does not count against the gateway. Gateway errors, timeouts and rate limits do count.

### Decision record

Every attempt stores a `routing_decisions` row: strategy, candidates with their scores and stats snapshot, chosen gateway, the reason in one line, and whether the choice was an exploration pick. `GET /v1/payments/{id}/decision` returns these rows.

### Performance budget

Routing must add under 5 ms at p99. It reads only Redis counters and cached gateway config, never Postgres, on the hot path. Routing has its own Redis connection with a 50 ms timeout. If Redis fails, routing uses static priority, records that it did, and leaves Redis alone for 2 s.

## Failure semantics

The central rule: a timeout is not a failure. A payment may fail over to another gateway only after the previous attempt is confirmed not charged. This section is the heart of the project; implement it test-first.

### Idempotency, at two levels

1. **Merchant to engine.** The `idempotency_keys` table stores merchant id, key, request hash, status, the payment id, a lease and the stored response, with a unique constraint on (merchant id, key). Claim the key as `in_progress` and create the payment (state `created`, plus its `payment.created` outbox event) in one short transaction. Do the work with **no transaction open**: a database transaction is never held across a gateway call. Then store the response and mark the key `completed` (D-012).
2. **Engine to gateway.** Every attempt has its own `attempt_id`, sent to the gateway as that gateway’s idempotency key. Retrying the same attempt on the same gateway can never create a second charge.

### Unknown outcomes

When a gateway call times out or returns a 5xx, the attempt moves to `unknown`. The status resolver then:

1. queries the gateway’s status API with the `attempt_id`, using exponential backoff with full jitter;
2. also accepts a webhook for that attempt, whichever arrives first;
3. stops at a resolution deadline (for example 60 seconds).

Only a confirmed `failed` or `not_found` result allows failover. If the deadline passes still unknown, the payment goes to `needs_review` and is never failed over automatically.

Details settled in Phase 4 (D-031):

- The resolver is a worker poll over attempts in `unknown` whose `next_check_at` is due, claimed with `FOR UPDATE SKIP LOCKED` and a lease, so several workers never check the same attempt twice and a crashed worker's check is retried after the lease.
- A `not_found` answer counts as "never charged" only if the response body says so explicitly, and only once the attempt is at least a few seconds old (a charge still in flight may not be visible yet). A bare 404, a 5xx from the status API, and `pending` are all "still unknown".
- A conclusive answer always wins, even after the deadline. A hard decline found this way ends the payment (`resolving -> failed`) with no failover.
- A payment in `needs_review` is re-checked every few minutes; proof of a charge moves it to `captured`, but it is never failed over from there.

### Late success after failover

A gateway can report success after the engine has already failed over and captured on another gateway. The engine must detect this as a double charge, keep the first capture, refund the second (or void it if not yet settled), write both ledger movements, raise a `double_charge_detected` event and alert. This path must have a dedicated test.

Settled in Phase 4 (D-032): the first capture stands, because the merchant was already told. The late charge becomes a row in `reversals` (unique per attempt, so it is scheduled once however many reports arrive), written in the same transaction as the attempt update and a `payment.double_charge_detected` or `payment.late_success_detected` outbox event. A worker then voids it, or refunds it if the void window has closed, using the reversal's own id as the gateway idempotency key. A reversal that is refused, or still failing after 8 tries, goes to `needs_review` and raises an ERROR log and a `payment.reversal_failed` event, because the customer's money is still taken. A payment in `needs_review` whose attempt is later confirmed charged moves to `captured` (`needs_review --CONFIRMED_CHARGED--> captured`). Ledger entries for reversals arrive with the ledger in Phase 6.

### Retry and failover policy

| Failure class | Examples | Action |
| --- | --- | --- |
| Hard decline | insufficient funds, invalid card, risk block | Stop. Return failed to the merchant. Never fail over. |
| Soft, definite | gateway rejects with a retryable code, rate limit | Fail over to the next candidate immediately, or after the failover wait if one is set |
| Unknown | timeout, connection reset, 5xx | Resolve first; fail over only if confirmed not charged |
| Config error | unsupported method, bad credentials | Mark gateway ineligible, alert, fail over |

Limits: at most 3 attempts per payment, and a total time budget per payment. The budget bounds when a new attempt may START (D-036); each gateway call keeps its own fixed timeout. A payment that stops moving (its process died, or the budget ran out) is continued by the worker's sweeper (D-037).

**Failover wait** (D-079 to D-081). A gateway can say "not charged" and charge later. `FAILOVER_WAIT` decides how long its "no" must stand:

- `off`: believe it at once.
- `fixed`: wait `FAILOVER_FIXED_WAIT` seconds, the same for every gateway.
- `learned`: the shortest of 0, 2, 5, 10, 20 and 30 s for which the 95% upper bound of "charged after that" is within the risk limit, from this gateway's own refusals of the last 7 days. Too little evidence, or no safe wait: 30 s. The limit is 1 in 200 failovers, or `merchants.failover_risk_limit`.

During the wait the attempt stays `unknown`, so nothing else is tried. A charge that appears is captured. After the wait, only a fresh "not charged" in answer to our own question allows failover. With `fixed` and `learned`, the gateway is also asked after the failover (`FAILOVER_FOLLOW_UP`, by default at 60, 180 and 600 s), so that a late charge is reversed even if its webhook is lost. Hard declines and configuration errors never wait. The 5-second rule for `not_found` still applies.

### Circuit breakers

Each gateway × method pair has a breaker with three states. It opens when the error-plus-timeout rate over a rolling window crosses a threshold with a minimum sample size. After a cooldown it goes half-open and lets a small share of traffic probe the gateway, closing again when probes succeed. Breaker state lives in Redis so every API instance sees the same state.

### Concurrency rules

- Only one active attempt per payment. Enforce it with `SELECT … FOR UPDATE` on the payment row, or a version column with conditional updates.
- Every state change is a conditional update (`UPDATE … WHERE state = <expected>`), so out-of-order events cannot move a payment backwards.
- State changes and their events are written in one transaction to an `outbox_events` table. A worker publishes from the outbox, so no event is lost if a process crashes.

### Inbound webhooks

Verify the HMAC signature over the raw bytes **before** touching the database, in constant time; a bad signature gets `401` and nothing is stored (D-028). Then, in one transaction: insert the event with `ON CONFLICT (gateway, event_id) DO NOTHING` (a conflict means a duplicate: acknowledge and stop), apply it through the same `applyAttemptOutcome` path the HTTP response uses, and record a `result` (`applied`, `duplicate`, `conflict`, `unknown_attempt`, `amount_mismatch`, `ignored`, `unsupported_type`). A failure rolls the whole transaction back, including the event row, and returns 5xx so the gateway's retry gets a clean second chance. Webhooks may arrive late, twice or out of order; the outcome decider handles all three.

Outbox event types written with the state change: `payment.created`, `payment.captured`, `payment.failed`, `payment.resolving`, `payment.needs_review`, `payment.refunded`, and `refund.created`, `refund.succeeded`, `refund.failed`, `refund.needs_review`. Delivery is at least once and consumers dedupe on the event id.

**Webhooks to merchants** (D-068). A merchant with a `webhook_url` is sent every event of its payments as `{"id", "type", "data"}`, with `X-Payorch-Event-Id` and `X-Payorch-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256 of "<t>.<body>">` made with its own secret. Any 2xx answer counts as received. Otherwise it is tried again with growing pauses, 15 times, and then marked `dead` with an alarm. An event can arrive twice and out of order.

**When too much comes in** (D-064). While more than 100 requests wait for a database connection, new payments and refunds are refused at once with `503 overloaded` and `Retry-After: 1`. Nothing has been stored or charged at that point, so repeating the request with the same key is safe.

### Invariants (always true, checked continuously)

- A payment has at most one net capture after reversals.
- The ledger balances: total debits equal total credits.
- Every captured attempt has matching ledger entries.
- A refund total never exceeds the captured amount.
- With a failover wait, no payment moves on before the refusal was believed.
- No attempt stays `unknown` past its deadline without moving to `needs_review`.

## Gateway simulator

The simulator is a separate service that behaves like three real payment gateways, including their bad behaviour. Benchmarks are only as believable as the simulator, so build it carefully and make every run reproducible from a seed.

Use invented gateway names (for example Alpha, Beta and Gamma), never real brands.

### Gateway API (per simulated gateway)

- `POST /charges` with an idempotency key: returns success, decline or error, after a simulated delay.
- `GET /charges/{idempotency_key}`: returns the true status, including charges that succeeded but whose response was lost.
- `POST /refunds` and `POST /voids`, both idempotent.
- Signed webhooks back to the engine for every charge and refund event.
- A daily settlement report (CSV) listing what the gateway believes it captured, used by reconciliation. Refund and void rows carry the client's idempotency key. Mistakes can be injected into the report without changing the ground truth (`PUT /sim/gateways/{gateway}/settlement-faults`).

### Configurable behaviour

Each setting is per gateway and per method, and can be changed live through the scenario API.

- Success rate, and the mix of hard declines versus gateway errors.
- Latency distribution (log-normal, set by p50 and p99).
- Timeout probability.
- “Ghost success” probability: the charge succeeds but the response times out. This is the case that causes double charges.
- Webhook behaviour: delay, drop rate, duplicate rate, out-of-order delivery.
- Rate limits.
- Fee schedule: percentage plus fixed fee, per method.
- Per-bank outages for UPI and netbanking.

### Scenarios

Scenarios are versioned files in `bench/scenarios/`, each a timeline of config changes plus a traffic profile and a seed:

- **steady:** all gateways healthy.
- **degradation:** one gateway’s success rate drops sharply partway through, then recovers.
- **flapping:** one gateway alternates between healthy and failing.
- **bank outage:** one bank fails on UPI across every gateway (no gateway can fix it; routing must not thrash).
- **ghost storm:** a high ghost-success rate on one gateway, to stress double-charge detection.
- **change of mind:** gateways that say "no" and charge later: one never, one often and soon, one rarely and late; the honest one changes halfway.
- **cost tradeoff:** a cheaper gateway that is slightly less reliable, to test the cost-aware strategy.

`POST /sim/scenarios/{name}/start` runs a scenario; the simulator exposes its ground truth (what really happened to every charge) for the invariant checker and the benchmark reports. `POST /sim/drive/{name}/start` runs a scenario and also sends its payments to the engine, one run at a time; the dashboard uses it (D-059). `live-demo` is an extra, three-minute scenario for showing a degradation live; the ones above are the ones for tests and benchmarks.

### Test cards

An instrument named `test_ok`, `test_declined`, `test_down`, `test_lost`, `test_ghost` or `test_double` (for UPI with a bank, `test_ok@arkb`) decides the outcome instead of chance. The fault hits the first gateway that sees the payment's reference; later ones succeed. Scenario traffic never uses these names, so benchmarks are not affected. `GET /sim/charges?reference=` returns the true charges of one payment (D-076).

## Ledger and reconciliation-lite

Every money movement is recorded as balanced double-entry ledger lines, and a daily job checks the engine’s records against each gateway’s settlement report. Both exist to prove that no money is lost or duplicated.

### Ledger

- Accounts: `gateway_clearing:<gateway>` (what it owes us), `merchant_payable:<merchant>`, `gateway_fees:<gateway>`, `refunds_payable:<merchant>` (promised to the merchant's customer, not yet confirmed), `customer_refunds_payable` (charges made by mistake).
- The merchant bears the gateway fee (D-014, D-048). A capture of amount A with fee f writes: debit clearing A, credit merchant payable A; then debit fees f, credit clearing f; then debit merchant payable f, credit fees f. The merchant is owed A − f.
- A refund writes two journals: when requested, debit merchant payable, credit refunds payable; when confirmed, debit refunds payable, credit clearing. A refused refund reverses the first.
- A double charge or late success writes debit clearing, credit customer refunds payable, and the opposite once reversed. The merchant's balance is never touched, and we absorb the fee.
- Ledger lines are immutable. Corrections are new lines, never edits.
- Each journal entry is written in the same transaction as the state change that caused it.

### Reconciliation-lite job

The job runs daily (and on demand) per gateway:

1. Load the gateway’s settlement CSV, idempotently by file checksum.
2. Match each settlement row to an attempt, refund or reversal by idempotency key. Movements newer than a grace period (10 minutes) are left for a later run, and a movement near midnight is looked for in the neighbouring day's report too.
3. Classify every difference: missing in the engine, missing at the gateway, amount mismatch, fee mismatch, status mismatch.
4. Write each one to a `recon_exceptions` table, and show them in the dashboard.

The job only reports; it never changes a payment or the ledger (D-051). On demand: `POST /internal/recon/runs?gateway=&date=` on the worker, with the admin key.

A ghost success that the status resolver missed shows up here as “missing in the engine.” This is the last safety net.

## Observability and dashboard

Every payment must be traceable end to end, from the merchant request through routing, gateway calls, webhooks and ledger writes. Every log line and span carries `payment_id` and `attempt_id`.

### Metrics (Prometheus)

| Metric | Labels | Used for |
| --- | --- | --- |
| `payments_total` | state (`captured`, `failed`, `needs_review`), method | Overall success rate |
| `attempts_total` | gateway, method, bank, outcome | Success rate per bucket. The first answer to each attempt, so each counts once |
| `attempt_latency_seconds` (histogram) | gateway, method | p50, p95, p99 latency |
| `routing_decisions_total` | strategy, gateway, method, exploration, stats | Traffic share per gateway |
| `routing_latency_seconds` (histogram) | none | Checks the 5 ms p99 budget |
| `breaker_state` | gateway, method | Breaker transitions over time: 0 closed, 1 half-open, 2 open |
| `failovers_total` | from, to, reason (`soft_failure`, `confirmed_not_charged`) | How often failover saves a payment |
| `unknown_resolution_seconds` (histogram) | gateway, resolved by (`poll`, `webhook`), outcome | How long unknown outcomes take |
| `double_charges_detected_total`, `late_successes_detected_total` | gateway | Should stay near zero |
| `invariant_violations` (gauge, worker) | none | Must be 0; not-a-number if the check could not run |
| `payment_fees_minor_total`, `payment_captures_total` | strategy, gateway, currency | Cost per success: the first divided by the second |

Money and state metrics are counted after the database commit (D-055). Labels come from small fixed sets, never payment ids.

### Tracing and logs

OpenTelemetry spans for the API request, routing decision, each gateway call, status resolution and outbox publishing. The trace context is stored with the payment, its attempts and its events, so later work by the worker or a webhook joins the same trace (D-056). Logs are structured JSON. Grafana shows the metrics and links to traces.

### Dashboard (Next.js)

- **Gateway health:** live success rate and latency per gateway and method, with breaker states.
- **Routing share over time:** how traffic shifts when a gateway degrades. This is the demo screen.
- **Payment explorer:** search a payment, see its attempt timeline, the routing decision with scores, webhooks received and ledger lines.
- **Can a gateway's "no" be trusted?** On the health screen: refusals, charges after all and the resulting wait per gateway; the payment page says why a payment waited.
- **Exceptions:** `needs_review` payments, double-charge detections and reconciliation exceptions.
- **Scenario control:** start a simulator scenario and watch the system react.
- **Checkout** (`/checkout`, D-077): a pretend shop. The visitor picks a test card, pays, and sees the engine's steps next to what the gateways really did.
- **Landing page** (`/`, D-078): what the project is and what was measured. The operator screens start at `/live`.

The browser only talks to the dashboard's own server, which holds the admin key and asks the engine, the simulator and Prometheus. Pages poll every 2 seconds. There is no login: the dashboard is bound to `127.0.0.1` and must get a login or stay private before any deployment (D-058).

## Testing, chaos and benchmarks

The project’s credibility rests on this section: tests that prove correctness under failure, and benchmarks with honest methodology that anyone can rerun.

### Test layers

- **Unit:** routing scoring, Thompson sampling bounds, failure classification, fee calculation, money arithmetic.
- **Property-based (jqwik):** generate random sequences of gateway responses, webhooks (late, duplicated, reordered) and crashes, and assert that the state machine never breaks an invariant.
- **Integration (Testcontainers):** the real API, worker, Postgres, Redis and simulator together.
- **Contract:** each gateway adapter against the simulator’s API.

### Chaos tests (must exist and pass)

1. Kill the API process mid-attempt; on restart, the payment resolves correctly.
2. Kill the worker while it is publishing from the outbox; no event is lost or applied twice.
3. Ghost success: the charge succeeds but the response is lost; the engine must not fail over until the status is confirmed.
4. Late success after failover: the double charge is detected and reversed.
5. Duplicate and out-of-order webhooks: no state regression.
6. Redis restart: routing falls back safely (static priority), and nothing corrupts.
7. Two concurrent requests with the same idempotency key: exactly one does the work.

### Invariant checker

A job compares the engine’s database with the simulator’s ground truth after every test run and benchmark. It asserts every invariant in the failure semantics section, and any violation fails the run.

Two parts (D-060): SQL checks in `db/checks/` run by the worker every minute, by the integration tests after each test and by `GET /internal/invariants`; and `make invariants`, which also compares every charge with the simulator's ground truth. `make chaos` runs all seven chaos tests on a throwaway stack.

### Benchmarks

1. **Strategy comparison by replay.** Run the same seeded scenario with each strategy (static, success rate, cost aware) and compare overall success rate, success rate during degradation, cost per successful payment, and failovers per 1,000 payments.
2. **Throughput and latency.** k6 load test: sustained payments per second at a fixed p99 latency target, and the routing overhead alone.
3. **Recovery.** Time from a gateway degrading to traffic shifting away, and from recovery to traffic returning.

Record every result in `docs/RESULTS.md` with the scenario file, seed, hardware or cloud instance size, commit hash and command used. Report what was measured, including results where a strategy did worse.

## Cloud infrastructure and deployment

The system deploys to AWS with Terraform, is built and released by GitHub Actions, and is torn down with one command after demos and benchmarks to keep costs low.

### AWS resources (Terraform modules in `infra/terraform/`)

| Resource | Service | Notes |
| --- | --- | --- |
| Network | VPC across 2 availability zones | Public subnets for the load balancer and, to save a NAT gateway, the services (only the load balancer accepts anything from the internet, D-071); subnets without internet for data |
| Services | ECS on Fargate | api, worker, simulator, dashboard; api and worker scale on CPU and queue depth |
| Entry | Application Load Balancer | HTTPS; routes the API and dashboard |
| Database | RDS PostgreSQL | Single-AZ to save cost; `keep_data = true` switches to Multi-AZ, backups and deletion protection |
| Fast state | ElastiCache for Redis | One small node; losing it costs only routing knowledge (D-045) |
| Queue | Amazon SQS with a dead-letter queue | Outbox events (D-067) |
| Secrets | AWS Secrets Manager | Database credentials, API keys, webhook signing secrets |
| Images | Amazon ECR | One repository per service |
| Monitoring | CloudWatch logs and alarms, plus Prometheus for the dashboard | Alarms on error rate, latency, queue age, dead letters, double charges, invariant violations and on the checker falling silent (D-073). Grafana and Tempo stay local |

### CI/CD (GitHub Actions)

1. On every pull request: lint, type-check, unit and property tests, integration tests with Testcontainers, `terraform plan`.
2. On merge to main: build and push images to ECR, run database migrations, deploy to ECS with a rolling update, run a smoke test.
3. `terraform apply` needs a manual approval step.
4. The chaos and invariant suites run nightly and on demand.

### Cost control

- An AWS Budgets alarm at a low monthly limit.
- `make down-cloud` destroys the stack; `make up-cloud` recreates it.
- Run cloud load tests in short sessions, then destroy.
- Local `docker compose` mirrors the cloud setup, so most work never touches AWS.

## Build phases

Build in twelve phases, in order. Each phase ends with working, tested code and a short explainer in `docs/learn/`. Do not start a phase until the previous one meets its exit check.

1. **Foundations.** Monorepo, docker compose (Postgres, Redis, services), CI with lint, type-check and tests, migrations, health endpoints, logging and tracing setup.
   - Exit: `make up` and `make test` work from a fresh clone.
2. **Simulator.** Three gateways with the full configurable behaviour, ground-truth endpoint and scenario runner.
   - Exit: a seeded scenario produces identical results on two runs.
3. **Core flow, single gateway.** Payments API, merchant idempotency, state machine, attempts with gateway idempotency keys, outbox, inbound webhooks.
   - Exit: idempotency and webhook tests pass, including duplicates and reordering.
4. **Failure semantics, multiple gateways.** Unknown-outcome resolution, failure classification, failover, late-success detection and reversal, circuit breakers.
   - Exit: chaos tests 3, 4, 5 and 7 pass.
5. **Routing engine.** Sliding-window stats in Redis, the three strategies, Thompson sampling, decision records, the explain endpoint.
   - Exit: in the degradation scenario, traffic visibly shifts away and back.
6. **Ledger and reconciliation-lite.** Double-entry journal, refunds, settlement CSV ingestion, exceptions table.
   - Exit: the ledger balances after every scenario, and an injected mismatch is caught.
7. **Observability and dashboard.** Metrics, Grafana dashboards, the Next.js dashboard screens.
   - Exit: a degradation scenario can be demoed live from the dashboard.
8. **Hardening.** Property-based tests, remaining chaos tests, invariant checker wired into every run.
   - Exit: all chaos tests pass and the invariant checker reports zero violations.
9. **Benchmarks.** Strategy replay comparison, k6 load tests, recovery timing; write `docs/RESULTS.md`.
   - Exit: every number is reproducible from a documented command.
10. **Cloud and docs.** Terraform stack, CD pipeline, cost controls; final README, `ARCHITECTURE.md`, `DECISIONS.md`, a 2-minute demo script.
    - Exit: deploy from scratch, run a scenario in the cloud, tear down with `make down-cloud`.
11. **Checkout and landing page.** Test cards in the simulator, a shop checkout that shows what the engine and the gateways did, a public-style landing page. Plan: `docs/plans/phase-11.md`.
    - Exit: every test card ends as promised on the real stack (`scripts/e2e-checkout.py`), with at most one charge kept.
12. **Trust-aware failover**. Learn how often and how late each gateway turns a "no" into a charge, and wait accordingly before failing over. Plan: `docs/plans/phase-12.md`.
    - Exit: the learned wait is compared with no wait and with fixed waits on the real stack, and the result is in `docs/RESULTS.md` whether it wins or not.

## Acceptance criteria and metrics to report

The project is done when every box below is ticked and the headline numbers are measured and written in `docs/RESULTS.md`.

### Acceptance criteria

- [x] Zero invariant violations across all scenarios and chaos tests.
- [x] No double charge survives: every injected late success is detected and reversed. (Shown by `scripts/e2e-phase4.sh` and the tests; the benchmark scenarios never needed a reversal.)
- [x] No failover ever happens on an unconfirmed attempt.
- [x] Adaptive routing beats static routing on success rate in the degradation scenario.
- [ ] Routing adds under 5 ms at p99. (Met at 40 payments/s only.)
- [x] Every payment’s routing decision can be explained through the API and the dashboard.
- [ ] The full stack deploys to AWS from scratch with Terraform and tears down with one command. (Written and rehearsed locally; never deployed.)
- [x] Every benchmark number is reproducible from a documented command and seed.

### Headline numbers to measure

| Number | How it is measured |
| --- | --- |
| Success-rate uplift during degradation | Adaptive versus static, same seeded scenario |
| Cost per successful payment | Cost-aware versus success-rate strategy, cost-tradeoff scenario |
| Sustained throughput at a p99 latency target | k6 against the local or cloud stack, instance size stated |
| Routing overhead at p99 | `routing_latency_seconds` histogram |
| Time to shift traffic after degradation | From scenario event to traffic share dropping, from metrics |
| Double charges caught | Ghost-storm scenario: injected versus detected and reversed |

### Resume bullets (measured; see RESULTS.md)

- Built a Java 21 / Spring Boot payment orchestration engine routing across 3 gateways with Thompson-sampling success-rate routing; raised success rate from 65% to 95% during a simulated gateway degradation.
- Designed timeout-safe failover with two-level idempotency and status resolution, with zero double charges across 280,000+ simulated payments and automatic reversal of late successes.
- Sustained 100 payments/s at 210 ms p99 (excluding gateway time) on a single laptop, with OpenTelemetry tracing and a live routing dashboard; wrote Terraform for AWS ECS and a GitHub Actions pipeline. (Say "deployed on AWS" only after it has been.)
- Designed trust-aware failover that learns from each gateway's record how long a refusal must stand before another gateway is tried; cut double charges from 36.1 to 0.5 per 1,000 failovers in a simulation with gateways that charge after refusing (144,000 payments per policy; always waiting 30 s was safer still, see RESULTS.md section 9).

## Instructions for Claude Code

Export this doc as Markdown, save it as `docs/SPEC.md` in the repo, and add a short `CLAUDE.md` at the repo root that points to it and repeats the rules below.

### How to work

1. Work one build phase at a time, in order. At the start of each phase, propose a short plan (files, interfaces, tests) and wait for approval before writing code.
2. Write the tests for failure semantics before the implementation, and keep them failing until the code makes them pass.
3. Never weaken or skip a failing test to make it pass. If a test seems wrong, explain why and ask.
4. Ask before deviating from this spec: changing the stack, dropping a requirement, or adding a dependency not listed here.
5. Keep each commit small and focused, with a clear message.

### Teaching rules (the owner must be able to defend every decision in interviews)

- Record every significant choice in `docs/DECISIONS.md`: the problem, the options considered, the choice, and the tradeoff accepted.
- At the end of each phase, write a plain-language explainer in `docs/learn/` covering what was built, why it works, and what could go wrong.
- Before implementing the hardest pieces (unknown-outcome resolution, late-success reversal, the state machine guards, Thompson sampling), walk through the design with the owner first and explain it in simple terms.
- Add comments in code only where the reasoning is not obvious, especially around concurrency and idempotency.

### Honesty rules

- Never invent or estimate benchmark numbers. Every number in `RESULTS.md` comes from a run with a recorded command, seed and commit.
- Report bad results too, such as a strategy that loses in a scenario.
- Use only simulated gateways with invented names. No real payment providers, no real card data, no real money.

### Code conventions

- Java 21 and Spring Boot 3 for the core services. Use records for value objects and sealed interfaces for outcomes (a gateway result is `Success`, `Declined`, `Failed` or `Unknown`), so the compiler forces every case to be handled.
- Money as `long` minor units with an explicit currency, never `double` or `float`.
- Domain logic lives in `libs/core` and `libs/routing` as plain Java, with no Spring or database code, so it can be unit-tested in isolation.
- Every state transition and lock is explicit SQL; never rely on JPA or Hibernate dirty checking for payment state.
- Every outbound HTTP call has explicit connect and read timeouts.
- Validate every external input: Jakarta Bean Validation in Java, Zod in the TypeScript apps (strict mode).
- All timestamps in UTC (`Instant`). IDs as UUIDv7.
