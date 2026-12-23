# Decision log

One entry per significant choice: the problem, the options considered, the choice, and the tradeoff accepted.
Entries marked **Pending SPEC update** were agreed in conversation; `SPEC.md` is edited in the phase named.

---

## Phase 1: Foundations

### D-001: JdbcTemplate (explicit SQL) over jOOQ
- **Problem:** the spec allows either. Money state needs visible row locks and conditional updates.
- **Options:** JdbcTemplate with hand-written SQL; jOOQ (type-safe SQL, needs code generation from the schema); JPA (ruled out by the spec).
- **Choice:** JdbcTemplate.
- **Tradeoff:** no compile-time checking of column names; SQL mistakes show up in integration tests instead. In return there is no code-generation step, and every `UPDATE ... WHERE state = ?` reads exactly as it runs, which is what has to be defended in an interview.

### D-002: Migrations run as a separate step, not on application startup
- **Problem:** who applies Flyway migrations?
- **Options:** Spring Boot runs Flyway at startup; a separate one-shot step.
- **Choice:** a one-shot Flyway container locally (`migrate` in `docker-compose.yml`); a CI/CD step in the cloud (as the spec's CD pipeline says). Services only connect. Tests run Flyway against the same `db/migrations` files.
- **Tradeoff:** one more moving part. Benefits: two API instances can never race on a migration, and a failed migration stops the deploy before new code runs.

### D-003: Java 21 toolchain on a machine running Java 25
- **Problem:** the dev machine has JDK 25; the spec says Java 21.
- **Choice:** Gradle toolchain pins Java 21 for compiling and testing (the `foojay` resolver downloads it if missing). Docker images use Temurin 21.
- **Tradeoff:** first build downloads a JDK. We never accidentally use Java 22+ APIs.

### D-004: Dependencies added beyond the spec's list (approved by the owner)
| Dependency | Why |
| --- | --- |
| Spring Boot Actuator | health/readiness endpoints and the Prometheus endpoint (the spec's Micrometer + Prometheus setup needs it) |
| Spotless + google-java-format | automatic Java formatting; `check` fails on unformatted code |
| ESLint (typescript-eslint, strict type-checked) + Prettier | TypeScript linting and formatting |
| Gradle `foojay-resolver-convention` plugin | automatic JDK 21 download (D-003) |

### D-005: Gradle version and pinned tool versions
- Gradle **9.9.4** (the 8.x line cannot parse the Java 25 version string when running Kotlin build scripts on this machine). The wrapper is committed, so nobody installs Gradle.
- Spring Boot **3.5.16** (spec says Boot 3, so not Boot 4). Versions of Spring-managed libraries (Flyway, Postgres driver, Lettuce, Testcontainers 1.21.4) come from the Spring Boot BOM, so they cannot drift apart.
- pnpm **10.34.10** via corepack (pnpm 12's corepack layout failed to start on Node 22); TypeScript 5.9 (the newest TypeScript major is not yet supported by typescript-eslint).
- The Docker build uses the official `gradle:9.9.4-jdk21` image rather than `./gradlew`: the wrapper's own download failed inside Docker Desktop's build network while `curl` worked. The tag matches the wrapper version.

### D-006: One shared Dockerfile for both Spring services
- `services/Dockerfile` takes `--build-arg SERVICE=payments-api|payments-worker`. The two services build the same way, so one file avoids drift. Compose passes the argument.
- Runtime image: Temurin 21 JRE, non-root user, OpenTelemetry Java agent 2.34.0 downloaded at build time.

### D-007: Structured logging with Spring Boot's built-in ECS format
- `logging.structured.format.console=ecs` gives one JSON object per line with no extra dependency (the spec lists "JSON logs (Logback)"; this is Logback underneath).
- `payment_id` and `attempt_id` go on the logging context through `LogContext` (libs/observability); the OTel agent adds `trace_id`/`span_id`. Verified in the running stack: log lines carry `trace_id`.

### D-008: Domain modules are kept plain Java by a test, not by habit
- `libs/core` and `libs/routing` have no dependencies. `PlainJavaTest` fails the build if Spring or the Postgres driver ever appears on their classpath.

### D-009: Redis client timeout is 2 seconds for now
- **Problem:** an explicit 500 ms timeout made the very first (cold) Redis connection fail, so the first `/actuator/health` after startup reported DOWN.
- **Choice:** 2 s for Phase 1. The timeout is still explicit (a Redis stall can never hang a payment), but not tuned.
- **Tradeoff:** to be revisited in Phase 5 with measurements. The routing hot path has its own 5 ms budget and will need a much tighter deadline plus a static-priority fallback.

### D-010: Test split: `test` vs `integrationTest`
- Fast unit tests run on `./gradlew test`. Testcontainers tests are named `*IT` and run on `./gradlew integrationTest`. `./gradlew check` runs both plus the format check. They are separate so the unit loop stays fast and Docker is only needed when it must be.

---

## Settled spec gaps (from the Phase 1 review)

### D-011: The eight payment states
`created`, `routing`, `attempt_pending`, `resolving`, `captured`, `failed`, `needs_review`, `refunded`; transitions as in the text diagram in `SPEC.md`. The attempt states are separate: `pending`, `succeeded`, `declined`, `failed`, `unknown`, `reversed`. **Applied to SPEC.md** (diagram restored as text).

### D-012: Merchant idempotency does not hold a transaction across the gateway call
- **Problem:** the spec said "insert the key first inside a transaction, then do the work". That blocks concurrent duplicates on the unique constraint instead of returning `409`, and holds a DB transaction open for the whole gateway call (up to 10 s).
- **Choice:** commit the key as `in_progress` in its own short transaction; do the work; store the response in a second short transaction. A concurrent duplicate finds the `in_progress` row and gets `409 request_in_progress`. Never hold a database transaction across a gateway call.
- **Pending SPEC update:** Phase 3.

### D-013: Late success after failover keeps the capture the merchant was told about
- The spec said "keep the first capture". But the late success comes from the earlier attempt, after the later attempt has already been captured and reported. Keep the capture the payment already records (`captured_attempt_id`) and reverse the late one, so the merchant never sees the capture change.
- **Pending SPEC update:** Phase 4 (to be confirmed in that phase's design walkthrough).

### D-014: Ledger models explicit steps, merchant bears the gateway fee
- Books are the orchestrator's; fees are passed through, so merchant payable = A − f. Modelled in steps: capture gross (Dr `gateway_clearing` A / Cr `merchant_payable` A); the gateway deducts its fee (Dr `gateway_fees` f / Cr `gateway_clearing` f); the fee is passed to the merchant (Dr `merchant_payable` f / Cr `gateway_fees` f). `refunds_payable` is dropped; a refund reverses against `merchant_payable` and `gateway_clearing`.
- **Settled in Phase 6:** see D-048, which brings `refunds_payable` back. SPEC.md updated.

### D-015: UUIDv7 generated by our own small, tested generator in `libs/core`
- No library; about 30 lines, easy to explain, unit-tested for ordering and format. Built in Phase 3.

### D-016: Trace backend
- Leaning towards Grafana Tempo, since Grafana is already in the stack. **Settled in Phase 7:** Tempo, see D-056.

---

## Phase 2: Gateway simulator

### D-017: Randomness is a hash of the decision's inputs, not a shared random stream
- **Problem:** benchmark runs must be reproducible, but requests arrive concurrently and in different orders each run. A single seeded stream would hand out numbers in arrival order, so outcomes would change.
- **Options:** one seeded PRNG stream; a PRNG per charge seeded from the idempotency key; a hash of the decision's inputs.
- **Choice:** every decision is `uniform(seed, gateway, method, reference#attempt, purpose)` (SHA-256). The idempotency key can't be used because attempt IDs are random UUIDs; instead the merchant `reference` (the engine will forward the payment's stable `customer_ref`) keys the draw. A different gateway for the same reference is an independent draw.
- **Tradeoff:** a SHA-256 per draw is slower than a PRNG (about 100k draws take about 1 s). Fine for a simulator. Outcomes are only reproducible if the traffic generator supplies stable references.

### D-018: Two clocks, and what "reproducible" means
- Virtual clock for headless runs and tests (exactly reproducible: identical ground-truth hash). Real clock for the live server and engine-in-the-loop benchmarks.
- **Honest limit:** in real time, which charges see a config change depends on wall-clock timing, so real-time runs are statistically equivalent but not byte-identical. Phase 9 benchmarks (engine in the loop) are real-time and must be reported that way. The hash is only a determinism proof for virtual runs.

### D-019: Failure modes are mutually exclusive slices of one draw
- `ghostProb`, `lateCompletion.prob` and `timeoutProb` are consecutive bands of a single uniform draw (validated to sum to at most 1), so the observed rates equal the configured rates exactly and a charge can't be both lost and ghost. A bank outage overrides everything.

### D-020: Added `lateCompletion` and `statusApiErrorRate` (approved deviation from the spec)
- Chaos test 4 (late success after failover) needs a charge that stays `pending` then succeeds, and chaos test 3 needs a status API that can itself fail. Neither is in the spec's list of simulator behaviours. Both default to off.

### D-021: A lost request is not stored; a ghost is
- A lost request (`timeoutProb`) leaves no charge: `GET` returns 404 `not_found`, which is what lets the engine confirm "not charged". A retry of the same key is a fresh attempt with a fresh draw. A ghost success is stored as `succeeded`; a retry with the same key returns that success instead of charging twice (gateway-level idempotency).

### D-022: Void window = the UTC day of capture
- The spec says "void it if not yet settled". The simulator defines "settled" as: the UTC day of the capture has ended. Voids are allowed only before that, only with no refunds; afterwards the engine must refund. The settlement CSV for a day lists captures, refunds and voids that occurred that day.

### D-023: Scenario files are JSON; control API additions
- JSON (not YAML) to avoid a new dependency; each file carries a `description`. Config patches in scenarios are dry-run against the config schema when the file is loaded, so a typo fails at load, not mid-run. Extra control endpoints (list, stop, reset, config, summary, windows) are additive to the spec's `POST /sim/scenarios/{name}/start`.

### D-024: Scope kept out of Phase 2
- State is in memory (a restart wipes it). Gateways do not retry failed webhooks (the drop rate models loss). Settlement mismatch injection for reconciliation arrives in Phase 6. Webhooks stay off in compose until the engine has an endpoint (Phase 3).

## Phase 3: Core flow, single gateway

### D-025: One outcome function for every source, and one addition to the state table
- **Problem:** the gateway's HTTP response and its webhook can both report the same attempt, in either order, at the same instant. Two code paths with their own rules would disagree.
- **Choice:** a pure `OutcomeDecider(paymentState, attemptState, outcome)` returns `Apply`, `Duplicate` or `Conflict`, and `applyAttemptOutcome` (one short transaction: `SELECT ... FOR UPDATE` on the payment row, re-read the attempt after the lock, guarded `UPDATE ... WHERE state = ? AND version = ?`, outbox row) is the only place payment state changes. A same-outcome repeat, or a stale "unknown" arriving after the truth, is a no-op. A contradiction (success for a declined attempt, decline for a captured one) changes nothing and is logged at ERROR.
- **Spec addition:** `resolving --hard decline--> failed`. The spec's table had no way out of `resolving` for a decline learned late. Failing over there would be wrong, because a hard decline is the customer's problem, not the gateway's.
- **Tradeoff:** the row lock serialises concurrent reports for one payment. That is the point, and it is cheap (one row, short transaction). Tested with 25 repetitions each of 6-way and 2-way races.

### D-026: Idempotency in practice (extends D-012)
- Claim = insert payment + key + `payment.created` event in one transaction; the key insert uses `ON CONFLICT DO NOTHING`, and a conflict rolls back the payment we just built. Concurrent identical requests queue on the primary key, so exactly one claims it.
- The lease (30 s) is what makes a crash survivable: a retry after expiry takes over by compare-and-set on the observed `locked_until`. **Takeover never calls the gateway again** for an attempt that was in flight; it parks it as `unknown`/`resolving`. A repeat call would be safe because the attempt id is the gateway's idempotency key, but parking is simpler to reason about, and Phase 4's resolver asks the gateway what happened.
- Request equality is on the canonical JSON (sorted keys), not raw bytes. Responses are stored as text, so replays are byte-identical.
- **Not tested:** a crash between the claim and the first routing step (the unit under test is reachable only by killing a thread at an exact point). The code path is the same resume loop as the mid-attempt case, and `drive()` handles `created` and `routing` states, but I have no test that forces it.

### D-027: Gateway responses default to Unknown
- Only explicit evidence means "not charged": 402 is a hard decline, 429 and 400/401/403 are definite failures. A 201 that does not parse, any 5xx, a 202, a timeout, a reset, an unexpected status: all `Unknown`. A real gateway can charge and then answer badly, and `Unknown` costs a resolution step while a wrong "failed" costs a double charge.

### D-028: Verify webhook signatures before storing anything
- If unverified events were stored, a forger could send a made-up event with a real event's id, occupy the `(gateway, event_id)` slot, and make the genuine delivery look like a duplicate. So a bad signature gets 401 before any insert, is logged and never stored. This is why `inbound_webhook_events` has no `signature_valid` column. Test: forged delivery, then the real one with the same event id still applies.
- A signed event for an unknown attempt, an amount mismatch, or a refund/void is acknowledged with 200 and recorded with a `result`, because retrying would not change the answer.

### D-029: Outbox publisher is at least once, with no ordering promise
- The worker locks unpublished rows `FOR UPDATE SKIP LOCKED`, publishes, marks, commits. A crash between publish and commit re-sends the row with the same `event_id`. Several publishers can run at once and never take the same row (tested: 4 publishers, 200 rows, no duplicates).
- **Tradeoff accepted:** with several publishers, two events of one payment can reach the queue out of order. Consumers must treat an event as "something changed" and read current state.

### D-030: Smaller Phase 3 choices
- `POST /v1/payments` returns 201 for a payment with a verdict (captured, failed) and 202 for one still in flight (resolving). A hard decline is `201` with `state: failed`, not an HTTP error.
- Money amounts are capped at 100 000 000.00 per payment (validation, not a business rule).
- **10-second budget not implemented yet:** with one gateway there is only ever one attempt, and the adapter has a fixed 3 s read timeout. The budget and `min(configured, remaining)` timeouts arrive with failover in Phase 4/5.
- A webhook that sends a payment back to `routing` calls `drive()` in the webhook request. Phase 4 moves this to a worker.
- The dev seed is a repeatable Flyway migration in `db/seed/`, mounted by compose and tests only.
- New dependencies, as listed in the spec's stack: jqwik 1.10.2 and WireMock 3.13.3 (test only). Nothing else.

## Phase 4: Failure semantics, multiple gateways

### D-031: The status resolver, and when a 404 may be believed
- **Problem:** after a timeout the engine must learn the truth before failing over, and the status API is itself unreliable.
- **Choice:** a worker job polls `payment_attempts` where `state = 'unknown' AND next_check_at <= now()` with `FOR UPDATE SKIP LOCKED`. It first pushes `next_check_at` out by a lease (30 s) in a short transaction, then calls the gateway with no transaction open (D-012). The pure `StatusResolver` judges the answer; an inconclusive one reschedules with exponential backoff and full jitter.
- **The 404 rule:** `not_found` means "never charged" only if the body says `status: not_found` AND the attempt is at least 5 s old. A bare 404, a 503 and `pending` mean "keep waiting". Believing a 404 too early is the one way to cause a real double charge, so this is the strictest rule in the system.
- **Deadline:** past `resolve_deadline` (60 s) with no conclusive answer, the payment goes to `needs_review` and is never failed over. A conclusive answer still wins after the deadline. Parked payments are re-checked every 5 min, and only proof of a charge moves them (to `captured`).
- **Tested by:** `StatusResolverPropertyTest` (jqwik: failover only on explicit evidence), `StatusResolverJobIT` (including 4 concurrent jobs checking 12 attempts exactly once each, and a 40x repeated backoff test).

### D-032: Late success keeps the first capture and reverses the late charge
- The merchant was already told "captured" (or "failed"); changing that is worse than the cost of one reversal. So the first outcome stands and the late charge is undone.
- `OutcomeDecider` returns `LateSuccess` when an attempt that was `failed` or `declined` reports `succeeded`. `double_charge` if the payment was captured by another attempt, else `late_success`. One transaction updates the attempt, inserts the `reversals` row (unique per attempt) and writes the outbox event, so ten concurrent reports of the same late success schedule exactly one reversal (tested 10 times).
- **Spec addition:** `needs_review --CONFIRMED_CHARGED--> captured`. Without it a payment that really was charged could sit in `needs_review` forever. `needs_review` is not a final state (`isFinal()` is `failed` and `refunded` only), and a failure verdict never moves it.
- **Reversal execution:** void first (cheap), refund if the gateway says the void window closed. The reversal id is the gateway idempotency key at every try, so a timeout followed by a retry cannot reverse twice. A refusal goes to `needs_review` at once; timeouts retry with backoff, then `needs_review` after 8 tries. Claiming a reversal increments `tries` and leases it, so two workers never execute the same one.

### D-033: A `libs/engine` module (not in the approved plan)
- The worker's resolver, sweeper and reversal executor must change payment state through the same gate and driver as the API. Copying them would let two implementations of the state rules drift. So `OutcomeApplier`, `PaymentRepository`, `PaymentDriver`, `GatewayClients` and the Redis breaker store moved out of `payments-api` into `libs/engine`, which both services use. Shared test support (scripted gateways, a migrated Postgres) lives in its `testFixtures`.

### D-034: Ledger entries for reversals wait for Phase 6
- Phase 4 records a double charge and its reversal in `reversals` plus the outbox. Phase 6 builds ledger entries from those rows. Building a ledger now would mean designing it twice.

### D-035: Circuit breaker: hand-written, Redis-backed, fails open
- Resilience4j is per-process and per-JVM-instance; the spec wants every instance to see the same breaker. The breaker logic is pure (`CircuitBreaker` over a `BreakerStore`) and tested with a fake clock; `RedisBreakerStore` keeps state in a string and events in a sorted set per `gateway:method`, with a TTL.
- **Fails open:** the breaker only chooses between gateways, it must never decide whether a payment can be taken. Any Redis error means "closed, no data". After a failure the store skips Redis for 5 s so an outage does not add the client timeout to every payment (tested with a mock).
- Writes are last-writer-wins: a lost update shifts a transition by a few requests, which is acceptable for load shedding. A config error trips the breaker immediately.

### D-036: The request budget bounds new attempts, not each call (deviation)
- The plan said each call's timeout would be `min(configured, remaining budget)`. I kept each call's fixed 3 s read timeout and let the budget (10 s) decide only whether a NEW attempt may start. Shrinking a call's timeout makes a healthy-but-slow gateway look like a timeout, which creates unknown outcomes we would then have to resolve. Worst case is a few seconds past the budget; the payment is still safe, and the sweeper continues it.

### D-037: The sweeper
- A payment left in `created` or `routing` (process died, or budget ran out) is driven on by the worker. One left in `attempt_pending` had a gateway call in flight when its process died, so it is parked as `unknown` for the resolver and never re-sent. A sweeper claims a payment by touching `updated_at`, so a second sweeper skips it.
- **Still untested:** a crash exactly between the idempotency claim and the first routing step (see D-026). The sweeper covers it by design; there is no test that kills a thread at that instant.

### D-038: Scheduling times use the database clock
- All `next_check_at`, `next_try_at` and `resolve_deadline` values are written and compared with Postgres `now()`, not the JVM clock, so the API, the workers and the queries agree on "now". While fixing a flaky test I first suspected clock skew; the real cause was a wrong test assertion (full jitter can pick a near-zero delay). The clock change stayed because it removes a class of bug, not because it fixed that test.

### D-039: The runtime image has no `jdk.random` module
- `RandomGenerator.getDefault()` threw at startup inside the `eclipse-temurin:21-jre` image. Every integration test passed because tests run on a full JDK; only the compose run caught it. The wiring now uses `java.util.Random` (thread-safe, always present). Tests still use `RandomGenerator.of(...)`, which is fine on a full JDK. Lesson: the compose end-to-end run is part of the exit check, not optional.

## Phase 5: Routing engine

### D-040: A 60-second window, not the spec's example of 5 minutes
- **Problem:** the window decides how quickly routing reacts and how quickly it forgives. With 5 minutes, a gateway that recovers is still judged on its outage for minutes afterwards.
- **Choice:** the last 60 s or 500 results, whichever is smaller, in 5 s slices. A slice is one Redis hash holding every gateway's counters, so a read costs the same at any traffic level.
- **Tradeoff:** less data means noisier rates (see D-041), and the window edge is only accurate to one slice.

### D-041: Near-ties go to static priority, and new buckets start optimistic
- Gateways within 3 points of the best count as tied. Without this, a 1-point difference that is mostly noise keeps moving traffic. The price: a gateway that is truly up to 3 points worse can keep its traffic.
- Every bucket starts as if it had 20 results at 98%. When a gateway's bad results expire, it looks healthy until proven otherwise, so it is tried again. A few new faults are enough to push it back out.
- A throwaway model compared these settings before any code was written; its numbers are not benchmark results.

### D-042: Routing learns only from the gateway's own faults
- Hard declines are not recorded at all. Timeouts, 5xx and rate limits count as faults when the call returns, and are not corrected if the payment turns out to have been charged: the gateway still failed to answer.
- This also decides whether cost-aware routing works. In the cost-tradeoff scenario, with declines left out, the cheap gateway has the better expected value up to roughly 875 rupees. With declines counted, only below about 65 rupees, which is less than any payment in the scenario.
- The cost of a failed attempt (5 rupees) is an assumption.

### D-043: Order of precedence: probe, exploration, best score
- An admitted half-open probe gets the payment whatever its score. Otherwise a recovering gateway with a bad record would never be chosen, and its breaker would never close.
- Exploration is Thompson sampling: draw from each gateway's Beta distribution, and if the winner is not the usual pick, use it. It is capped by a token budget at 5% of first attempts per process. A shared cap would cost another Redis call for a limit that only needs to be approximate.
- Failover attempts do neither, unless a probing gateway is all that is left.
- The breaker does not open in the degradation scenario: gateway faults are about 33% of calls and it opens at 50%. The score is what moves the traffic.

### D-044: Routing's own Redis connection, and scripts instead of pipelines
- Routing uses a separate connection with a 50 ms timeout that fails at once while disconnected. After a failure it leaves Redis alone for 2 s and uses static priority. The other Redis users keep their 2 s timeout (D-009).
- **Measured mistake:** the first version used Spring's `executePipelined`. Redis reported about 6,500 new connections for about 3,200 payments: Spring opens one per pipeline. Reads and writes are now Lua scripts on the shared connection, and a test counts connections.
- The read path is exercised 300 times at startup, because on a cold JVM the first reads exceeded 50 ms and sent early payments to static priority.

### D-045: Only one driver starts an attempt, and losing that race is normal
- **Bug from Phase 4, found by the live run:** 4 of 12,152 requests returned a 500. When a gateway answers with an error, its `charge.failed` webhook can arrive while the request is still running. Both threads found the payment in `routing` and started the next attempt. The database allowed only one, so nobody was charged twice, but the loser threw an exception and left its idempotency key `in_progress`.
- **Fix:** the loser returns, and the request answers `202` with the payment as it stands. `drive()` now also leaves an in-flight attempt alone. Only `recover()`, used by the sweeper and by an idempotency takeover after the lease expired, may park one as unknown; before, a losing thread could do that to a live attempt.
- **Tested by** `PaymentDriverRaceIT` (3 concurrent drivers, 10 repetitions; every one failed before the fix).

### D-046: Gateway configuration and decision records
- `gateway_configs` has one row per gateway and method, because fees and priority differ by method. It is cached for 5 s and reloaded in the background, so a payment never waits for Postgres to route (except the first one after startup).
- A decision row is written in the same transaction as its attempt, with every candidate's numbers including the random draw. A payment that found no eligible gateway has no attempt, so it has no decision row; that case is only logged.
- Banks are a fixed list in code and unknown ones share a bucket, because the instrument comes from the merchant and must not be able to create unlimited Redis keys.

### D-047: Breaker states and stats are read at the same time; what was measured
- **Problem:** the 5 ms p99 routing budget. One decision needs two Redis reads, and doing them in turn put p99 between 5 and 10 ms.
- **Choice:** the stats read runs on a virtual thread while the caller reads breaker states.
- **Measured** on one laptop with the whole stack in Docker Desktop, about 20 payments/s, one minute after warm-up, share of decisions within 5 ms:

| Version | Within 5 ms | p99 bucket |
| --- | --- | --- |
| Pipelines (a new connection each time) | 860 of 1268 (67.8%) | 10 to 25 ms |
| Scripts on one connection | 1229 of 1252 (98.2%) | 5 to 10 ms |
| Scripts, both reads at once | 1266 of 1275 (99.3%) | 3 to 5 ms |

- **Limits of this measurement:** low load and a warm JVM. During roughly the first 90 s after a start under load, some reads exceed 50 ms and those payments use static priority (139 decisions in the recorded run), so p99 over a whole run is higher. Phase 9 measures under real load.
- **Live degradation run** (`bench/results/phase5-degradation-success-rate.json`, seed 42, commit a7f976a, `make sim-drive SCENARIO=degradation SEED=42`): 12,152 payments, no errors, no payment charged twice. Alpha's share of first attempts was 82 to 96% before the drop at 200 s, 0.3 to 3.2% from 210 s to 400 s, and 89 to 95% from 450 s. This shows that traffic moves; it is not a comparison with static routing, which is Phase 9.

## Phase 6: Ledger and reconciliation-lite

### D-048: Chart of accounts
- `gateway_clearing:<gateway>`, `merchant_payable:<merchant>`, `gateway_fees:<gateway>`, `refunds_payable:<merchant>`, `customer_refunds_payable`. The journals are listed in SPEC.md.
- **The merchant bears the fee** (D-014); the spec had it as our expense. The fee still passes through `gateway_fees`, so what stays in that account is exactly the fees we absorb on reversed charges.
- **`refunds_payable` is back** (D-014 had dropped it). Between "requested" and "confirmed" the merchant no longer has the money and the customer does not have it yet. Without this account that money is invisible.
- **Mistaken charges go to `customer_refunds_payable`**, never through the merchant's balance: the merchant sold one thing and is owed for one thing.

### D-049: The database guards the books
- A journal must balance when its transaction commits (deferred constraint trigger: lines arrive one at a time, so checking each insert would always fail). Lines cannot be updated, deleted or truncated. `UNIQUE (event, ref_id)` makes booking the same event twice impossible.
- **Why in the database:** the code is where the bugs are. A rule in the code protects only the code paths that remember it.
- **Limits:** a superuser can switch triggers off (the tests do, to clean up). The deployed app should not connect as the owner of the tables; that belongs to Phase 10. The trigger also adds a small query per line at commit; Phase 9 measures it.
- Bookings are made inside the transaction that changes the state, for the same reason as the outbox (D-029). "Captured but not booked" cannot exist.

### D-050: Refunds reserve first, then the worker calls the gateway
- **Reserving is one statement:** `UPDATE payments SET refund_reserved_minor = refund_reserved_minor + x WHERE state = 'captured' AND refund_reserved_minor + x <= amount_minor`. Two simultaneous refunds queue on the row, and the second sees the first. A read followed by a write would let both pass. A CHECK constraint backs it up.
- **The API never calls the gateway for a refund.** Claiming the key, reserving and storing the response therefore fit in one transaction, and the lease of D-012 is not needed: a refund key is never half done. The cost is that the merchant gets `202 pending`, not the final result.
- A refused request (too much, wrong state) rolls back completely, so it does not use up its key.
- **Refusal and not knowing are different.** A definite refusal releases the money. If all 8 tries time out, the money may have moved, so it stays reserved and the refund goes to `needs_review`.
- The payment becomes `refunded` only when successful refunds add up to the whole amount. The gateway keeps its fee, so a full refund leaves the merchant owing that fee.
- Refund webhooks are still acknowledged and ignored: the worker retries with the same id until it has the answer itself.

### D-051: Reconciliation reports and never repairs
- The report can be wrong, and a job that quietly fixed the books would hide the engine bug that broke them. A person decides.
- **Order:** fetch the report, then read our records. The other way round, a payment finishing in between would look like a difference.
- **Grace period (10 minutes):** newer unmatched rows are "undecided", neither a difference nor a match. It must be longer than the 60 s resolution deadline.
- **Midnight:** we may learn at 00:00:03 about a charge made at 23:59:59. A movement missing from one day's report is looked for in every report from the day we asked to the day we learned.
- A report with one unreadable line is rejected whole. Skipping the line would hide money.
- Rerunning updates the same exception row; when a difference is gone, its row is closed, not deleted.
- **What it cannot see:** a mistake that both sides make in the same way, and anything the gateway leaves out that we never recorded either.

### D-052: Fees are stored per attempt, on every path
- Found while planning: the fee was reported with each success and then dropped, and status checks did not read it at all. It is now kept from the response, the webhook and the status API.
- If a gateway reports no fee, the capture is booked with fee 0 and reconciliation raises a `fee_mismatch`.

### D-053: One scenario at a time, and what running three stacks at once showed
- `scripts/ledger-scenarios.sh` runs the six scenarios one after another on one throwaway stack.
- **Result (seed 42, commit 8b5cc7d):** 58,701 payments and 1,071 refunds, 0 request errors, the books correct after every scenario, and all 15 injected report mistakes caught each time. Raw output: `bench/results/phase6-ledger/`. The run is in two parts because Docker Desktop restarted during flapping, which was then run again from the start.
- **First attempt:** three stacks side by side, to save time. The books were right in all six scenarios, but about 10% of requests got no answer within 30 s, all in the first 100 s of a run. I first blamed cold JVMs; warming them up did not help, so that was wrong.
- **Measured cause:** three Postgres instances flushing to one laptop disk made commits slow. A database connection was held for 21 ms on average instead of 3 ms, and more than 1,000 requests queued for the API's 10 connections. One stack alone at the same traffic: nobody waiting, 9% of the pool's capacity used.
- **Known weakness, not fixed here:** when the database is slow, the API accepts every request (virtual threads cost nothing) and lets it wait up to 30 s per connection. It should refuse early with a 503. No money goes wrong, because the sweeper finishes such payments and a retry with the same key finds them. To be decided with the load tests (Phase 9).

### D-054: The end-to-end script makes a real double charge
- The Phase 4 script inserted a `reversals` row by hand, so detection itself was never exercised live. The new ledger check exposed that: it reported a charge reversed that had never been booked.
- Now alpha refuses a payment with a definite 429, beta captures it, and alpha then processes the charge after all and reports it with its own signed webhook.

## Phase 7: Observability and dashboard

### D-055: Metrics count what committed, once
- An outcome can be applied inside a larger transaction (webhooks do that). Counting when the method returns would count payments that then roll back, so counters run in an after-commit hook. Tried the obvious way first: 7 of 8 tests passed and the rollback test failed.
- `attempts_total` counts the FIRST answer to an attempt. An attempt that went unknown and later succeeded is one `unknown` here and one `succeeded` in `unknown_resolution_seconds`; counting it in both would inflate the success rate.
- **Cost per success is two counters**, not one number. An average per server cannot be combined into an average over all servers; sums can.
- The double-charge counters exist at zero from startup. Otherwise the first double charge creates the series at 1, and Prometheus sees no increase.
- Counters live in memory: a crash between commit and count loses one. Metrics are for watching; Postgres stays the truth.

### D-056: One trace per payment, continued by whoever does the next step
- A payment can outlive its request: the worker may settle it a minute later. The W3C trace context is saved with the payment, each attempt and each outbox event, and later work resumes it as a child. The alternative, a separate trace with a link, is purer but makes a reader jump between traces to follow one payment.
- **Polling is not recorded.** The jobs query the database several times a second. Traced, they would bury the payments. The work they find is recorded, because resuming a payment's trace leaves the muted context.
- The code uses only the OpenTelemetry API; the Java agent supplies the rest, and without it every call does nothing. Tests check which trace an attempt belongs to, not the spans themselves; those were checked live.
- **Tempo** (D-015) runs as one container with local storage, 24 h retention, version 2.10 rather than the new 3.x line. With Tempo stopped, 1,117 payments ran with 0 errors: export happens in the background and drops what it cannot send.
- **Cost:** measured with `scripts/tracing-overhead.sh`, the engine's own time per request was 44.6 ms with export, 36.4 ms without, and 33.6 ms with export on but Tempo stopped. The last figure shows that run-to-run noise is about as large as the effect, so all this says is "roughly 10 ms or less on a laptop". To be measured properly in Phase 9.

### D-057: Operator switches live in Postgres
- The strategy and gateway settings are read through the same 5-second in-memory copy (D-043's catalog), so a switch needs no restart, reaches every instance and survives a crash. A decision reads the strategy once, so it can never mix two.
- Switching off the last enabled gateway of a method is refused. The check locks all rows first: two operators switching off different gateways at the same moment must see each other.
- Admin routes have their own filter, registered by URL pattern, so the server's own path handling decides what is an admin route. Gateway webhooks share the `/v1/gateways` prefix and are exempt: they are checked by signature.
- The dev admin key is a published default, like the dev merchant key. Phase 10 must set a real one.

### D-058: The dashboard: a server in the middle, polling, no login
- **The browser never gets the admin key.** It talks to the Next.js server, which adds the key. A test builds the real dashboard, searches every file a browser can download, and checks every page and API answer for the key. Leaking the header name on purpose makes that test fail.
- **The browser names a chart, it does not send a query.** An open Prometheus proxy would let anyone with the page run any query.
- **Polling every 2 seconds, no WebSockets.** Prometheus only has new numbers every 2 seconds anyway. The next request waits for the previous answer, so a slow server gets fewer requests, not a pile.
- **No login, this machine only.** That alone is not enough: any website open in the same browser is on this machine too. Changes are therefore accepted only from the dashboard's own origin (against cross-site request forgery) and only local host names are answered (against DNS rebinding). All other ports in `docker-compose.yml` are now bound to `127.0.0.1` as well, because the admin API behind them uses a published dev key.
- **Charts over time come from Prometheus, payments from Postgres.** Metrics are cheap to read over time but can never list payments; Postgres is the opposite.
- **A rate needs data.** The success-rate chart shows a gap when a gateway had fewer than 5 attempts in 15 seconds. Without this, one or two attempts made the line jump between 0% and 100%.
- **Known gap:** often no reason is shown for a failed or declined attempt. The gateway's webhook tends to arrive before its HTTP answer and carries no reason code, and the later answer changes nothing.

### D-059: A scenario run started from the dashboard follows its payments to the end
- The code that sends a scenario's traffic was a command-line script. It is now shared: the simulator can run it too, so one click starts the scenario and its traffic together. The simulator already holds the scenarios and the clock; a second service for this would add nothing.
- **One run at a time, and the next has to wait until every payment has settled.** Starting a scenario resets the simulator. A gateway that has forgotten a charge would tell the engine "never charged" about a charge that happened, and the engine would rightly believe it and fail over. The other endpoints that reset the simulator are locked during a run for the same reason.
- "Stop" ends the traffic and puts the gateways back to normal, but leaves charges and webhooks in flight alone.

## Phase 8: Hardening

### D-060: The invariant checker looks from two sides
- **Inside:** two SQL files in `db/checks`, where every returned row is a violation. The worker runs them every minute (`invariant_violations`), the tests run them after every integration test, a person can run them with psql. All use the same files.
- **Outside:** `scripts/check-invariants.py` also compares with the simulator's ground truth. This is needed: we made the engine "forget" a real charge in a way that was consistent in its own books, and both SQL files found nothing. Only the comparison did. In production, the settlement report plays this role (reconciliation).
- **It never repairs.** A violation means the code has a bug, and an automatic repair would hide it.
- If the check itself fails, the metric is NaN, not 0. Zero would claim that all is well.
- **Tradeoff:** the checks scan whole tables. That is fine here; with years of data they would look only at recently changed payments.

### D-061: Tests are checked by default and must say why not
- A JUnit extension, found automatically, checks the invariants after each integration test. Tests that build impossible rows by hand carry `@BrokenOnPurpose("why")`. A new test is covered without anyone remembering to ask.
- Turning it on flagged 34 tests. All were hand-made rows, not engine bugs. Where possible the test now goes through the real engine instead (all reversal tests, for example); the rest are labelled.

### D-062: One property test against the real database, not a model
- **Options:** test the pure state machine with random events (already done in `libs/core`), or drive the real SQL, locks and workers.
- **Choice:** the second as well, because the mistakes that remain are between the parts: a crash after the charge, two workers at once, a webhook overtaking an answer.
- The fake gateway separates what it did from what it says. The test compares what each customer really paid with what our database says.
- **The first version was too weak.** We planted four bugs (failover after a timeout, the sweeper treating a lost call as failed, a lost refund answer booked as failed, reversals retried with a new id). Two of them survived 100 histories, because every webhook arrived before the workers ran and corrected the mistake. After changing the order, all four are caught within 9 histories.
- **Result:** 1,000 random histories, no violation (seed 7906051369768140293, commit 0b83381). Every `make test` runs 100, the nightly build 1,000.
- **Tradeoff:** parallel steps make a failing seed not perfectly repeatable, and the test takes about 45 seconds.

### D-063: Kill tests must prove that they hit something
- `scripts/chaos-kill.py` uses `docker kill` and fails if no payment was mid-attempt at that moment. The first version passed every correctness check while its kill had hit nothing.
- The API kill runs with webhooks off. A webhook arrives before a slow gateway's answer and would settle the payment, so the status check would not be tested.
- Consumers may see an event twice after a crash, always with the same `event_id`. Exactly-once delivery is not possible between a database and a queue; at-least-once plus an id is.

## Phase 9: Benchmarks

### D-064: Too much at once: refuse early
- When requests arrive faster than the database can take them, they queue for a connection. Every request then waits for all before it, and in the end most time out, after the work for them was done.
- **Choice:** while more than 100 requests wait, new payments and refunds get `503` and `Retry-After: 1` at once, before anything is stored. A refusal is a clear answer: nothing happened, the same key can be used again. A timeout is not.
- Webhooks, reads and the worker are never refused. They finish payments that exist already.
- **Tradeoff:** 100 is a guess that fits this machine. It should follow the number of connections and the time a request holds one.

### D-065: Why the engine is slower than expected, and what we did not change
- The first measurement was a surprise: half a second of our own time at 200 payments/s. We looked for the reason before publishing any number.
- **What it is not** (each was tried): a pool of 10, 20 or 30 connections, the tracing agent, the number of threads that run virtual threads. None moved the limit much.
- **What it is:** each payment makes about 15 small transactions. Each one waits for the disk, and each takes CPU in both the API and Postgres. The gateways, the load generator and both services share one laptop CPU, which is full at the limit.
- **A cold JVM is a different program.** CPU per payment fell by almost half in the first two to three minutes. All runs now warm up first; early trial numbers were thrown away.
- **Not changed on purpose:** `synchronous_commit = off` would remove most of the waiting. It also means that a power cut can lose a payment we have already confirmed. Never for money.
- **What I would do next:** fewer transactions per payment (claim and route together, cache the API-key lookup), then more copies of the API on separate machines. The database would be the next limit.
- The pool grew from 10 to 20: a little less waiting at the peak, no harm.

### D-066: How the benchmarks are made honest
- **Our own time, not the gateway's.** In load tests every gateway answers in exactly 50 ms, and we report the rest.
- **k6 sends at a fixed rate**, whether or not answers come back. A client that waits for each answer slows down with the server and hides the problem ("coordinated omission").
- **The same luck for every strategy.** The simulator decides each charge from the seed, the gateway and the order's reference. All three strategies meet the same customers.
- **Side by side.** The three strategies run at the same time on three stacks, so a slow minute of the laptop hits all of them. Postgres keeps its data in memory there, because three databases on one disk would measure the disk. The load tests use the real disk.
- **Every run ends with the invariant checks**, and a result file names its commit, seed, hardware and command. `bench/report.py` makes the tables from those files; none is typed by hand.
- **A run we threw away.** The first comparison shared the laptop with builds and tests, and the engine refused some payments. We stopped it and repeated everything. The same scenario and seed then differed by up to 0.2 points, which shows how small a difference means nothing.
- **Limits:** one laptop, client and server on the same machine, an invented model of banks. The comparison between strategies is meaningful; the absolute success rates are not those of any real bank.

## Phase 10: Cloud

### D-067: SQS through the AWS SDK, behind our own interface
- The spec named Spring Cloud AWS. **Changed:** the plain AWS SDK. We need three calls (send, receive, delete); the framework would add automatic configuration and its own listener threads, and hide the acknowledgement, which is the part that matters.
- `Queue` now has `receive` and `ack`. One contract test runs against both implementations (Redis, and ElasticMQ, a server that speaks SQS's protocol): an acknowledged message never returns, an unacknowledged one does, and one that nobody can handle is set aside after 5 deliveries.
- **A dependency that repeats requests.** The SDK brought in Apache's HTTP client. Spring uses that one as soon as it sees it, and it sends a request again by itself after a 503 with `Retry-After`. Our load-shedding test noticed: a refusal suddenly took exactly one second. The gateway client was not affected, because it names the JDK's client, but a library that quietly repeats a charge is the worst thing that could happen here. The library is excluded, and a test now checks that a charge is sent exactly once, whatever the gateway answers.
- **One queue, not three.** The spec listed queues for status resolution and merchant webhooks too. Both are "do this at a certain time, and again if it fails", with state we want to see and query. Rows in Postgres with a due time and a lease do that already.

### D-068: Webhooks to merchants
- **Store, then acknowledge, then send.** The consumer only writes a row, with the event id as primary key, so an event delivered twice becomes one webhook. A merchant that is down for an hour holds up nobody.
- **The signature covers the time.** `t=<seconds>,v1=<HMAC of "seconds.body">`. Without the time, a recorded message could be replayed months later with a valid signature.
- 15 tries with growing pauses, then `dead` and an alarm. A merchant may still get an event twice (we died after it answered), always with the same id and body.
- **No redirects, https only** (http only with a local switch). A redirect could point our worker at an address inside our own network. **Known gap:** a merchant's own https URL could do that as well. The operator sets these URLs today; before merchants may set them, private addresses must be blocked.
- Order is not guaranteed. The merchant should read the payment's current state, as our own consumers do.

### D-069: The services cannot change the ledger, even if they try
- They connect as `payorch_app`, which may add ledger rows but not update or delete them, and owns no table. So neither a bug nor an injected query can switch off the triggers that guard the books. Until now the only guard was triggers, which the tables' owner can disable.
- Compose uses the same user, so every local run, benchmark and chaos test would show a missing permission.
- New tables are invisible to the services until their own migration grants access. Forgetting it fails at once and loudly, which is the better failure.

### D-070: Published keys work locally and are refused elsewhere
- `make up` needs no setup because the development keys are in the repository. The danger is deploying with one of them. In the cloud `PAYORCH_REQUIRE_REAL_SECRETS` is on, and a service with a short or default key does not start.
- Terraform makes up every key and writes it to Secrets Manager through "write-only" arguments, so the values are neither in its state nor in a plan. One exception: the private key of the self-signed certificate, which has no such argument. It is only used without an own domain.

### D-071: Network: tasks in public subnets, no NAT gateway
- **Changed from the spec**, which puts the services in private subnets. They need a way out (images, logs, secrets, SQS), and a NAT gateway for that costs more than all tasks together, idle or not.
- The tasks have public addresses, but no security group accepts anything from the internet except the load balancer's. The data stores stay in subnets without any way out.
- **Tradeoff:** one wrong security group rule would expose a task, where a private subnet would still protect it. For real money I would pay for the NAT gateway or VPC endpoints.

### D-072: Migrations run in a container before each service starts
- **Options:** a separate step in the pipeline, inside the application, or a container in the same task that must succeed first.
- **Choice:** the last. It cannot be forgotten, works the same for the first deploy and every later one, and only this container gets the owner's password. Flyway takes a lock, so several tasks may start at once.
- **Tradeoff:** old and new versions run side by side for a minute, so a migration must not break the version before it.

### D-073: Alarms from log lines
- The services write an unmistakable line when something is wrong with money. CloudWatch counts those lines. That needs no metrics pipeline in the cloud, and the alarm and the explanation are the same text.
- **Silence is an alarm too.** The invariant checker logs its result every minute, zero included. If that line stops, nobody is checking.
- The alarm topic is not encrypted: CloudWatch may not use the free AWS-managed key, and every alarm would be dropped without an error.

### D-074: Three roles for GitHub, no stored AWS key
- GitHub proves with a signed token which repository and which job is asking. A pull request may only look; a merge to main may only push images; only a job that a person approved may change anything.
- The plan role cannot read secret values, so pull requests plan with `-refresh=false`: they show what the code would change, not what somebody changed by hand.
- **Tradeoff:** the deploy role is powerful, because it creates everything. Its only protection is the approval, so the reviewer on the `production` environment is not optional.

### D-075: The dashboard has a password when it is not local
- HTTP Basic over HTTPS, one shared password, plus an address allow-list in front. Enough for a demo with one operator. A team would need accounts and a record of who changed what.
- A browser adds that password to requests from other websites as well, so the check that changes come from our own page stays.
- Without an own domain the certificate is self-signed. The browser warns, but the password never travels unencrypted.

## Phase 11: Checkout and landing page

### D-076: Test cards, and the fault belongs to the first gateway
- **Problem:** a visitor should be able to cause one exact failure and see it end well, every time.
- **Options:** switch a gateway's configuration for a moment, or let the payment itself carry the wish, as the test cards of real providers do.
- **Choice:** the payment. Changing a gateway would hit everybody else's payments, has to be undone even if the browser is closed, and two visitors would disturb each other.
- **The first gateway that sees the payment fails, whichever that is.** With "alpha fails", the adaptive router would avoid alpha after a few tries, rightly, and the demo would show nothing.
- `test_ghost` also loses the webhook. Otherwise the webhook answers within a second and nobody sees the engine asking.
- **The engine knows nothing about test cards.** They live only in the simulator, so the demo runs exactly the code that every other payment runs.
- Resetting the simulator is locked for 30 seconds after a test charge, for the reason in D-059: a gateway that has forgotten a charge would say "never charged".
- **Tradeoff:** the failures are real for the statistics too. Somebody who breaks many payments pushes traffic away from the gateways that failed, until those results are too old to count.

### D-077: The dashboard's server is also the shop
- **The browser names a card and a method, nothing else.** Price and merchant key stay on the server, and an order with any extra field is refused. A shop that takes the price from the browser sells at the customer's price.
- **The browser makes the idempotency key, once per order.** If the answer gets lost between browser and shop, sending the order again is safe. That is the same problem as between engine and gateway, one step earlier.
- The shop pays through the public API with its own key, like any merchant. Only the "what the engine did" part uses the admin key.
- The page finds the payment by the order's key, not by the payment's id. The id is only in the answer, and the answer can take seconds, which are the interesting ones.
- **"What the gateways really did" comes from the simulator, not from us.** An engine that grades itself proves nothing.
- **Tradeoff:** one server now holds two keys. Fine for a demo; a real shop would be a separate program without the admin key.

### D-078: A landing page that cannot exaggerate
- The structure is inspired by hyperswitch.io, an open-source payment platform: dark opening, one large picture, tiles with numbers. Text, drawing and colours are our own.
- **Every measured number on it carries the sentence of `RESULTS.md` it comes from, and a test compares them.** If a new benchmark changes the results, the test fails until the page is right.
- It also shows the goals that were missed. Without them, the good numbers would be harder to believe.
- The picture is SVG computed from box coordinates, without a 3D library or image files. It stops for people who asked their system for less motion, and everybody can pause it.
- The operator screens moved from `/` to `/live`.

## Phase 12: Trust-aware failover

### D-079: How long must a gateway's "not charged" stand?
- **Problem:** we fail over when a gateway says "not charged". Some gateways charge later anyway (in India this is known as late authorisation). Then the customer has paid twice until we notice and reverse it.
- **Options:** believe it at once (what we did until now), the same fixed wait for everybody, or a wait per gateway, learned from what that gateway did after its earlier refusals.
- **Choice:** learned. After a "no" the engine asks again at 0, 2, 5, 10, 20 and 30 s, and later at 1, 3 and 10 minutes. For each possible wait it counts the refusals that became a charge after it, and takes the shortest wait that is safe enough.
- **"Safe enough" is an upper bound, not an average.** No charge in 20 refusals does not mean "never": the true share can still be 14%. We use the 95% Clopper-Pearson bound and compare it with a limit, by default 1 double charge in 200 failovers. That takes 598 clean refusals.
- **Too little evidence means the longest wait.** A gateway has to earn a short one.
- **If even 30 s is not safe enough, we fail over after 30 s and say so.** Never failing over would lose more sales; a double charge is still found and reversed.
- **Tradeoff:** customers wait, up to 30 s after a refusal. What that costs in lost customers is not measured.

### D-080: Waiting is not a new state
- While we doubt a "no", the attempt stays `unknown` and the payment `resolving`, as after a timeout. One active attempt per payment, the deadline, the webhook path and crash recovery therefore work without a change.
- **A second "no" does not shorten the wait**, and a webhook never ends it. Only a fresh answer to our own question, asked after the wait, allows failover. A webhook can be an old message that arrives late.
- If the charge appears during the wait, it is simply captured: no second gateway and no reversal.
- **The trial run found a bug that all tests had missed.** A round of status checks took as long as its slowest check, and a check that fails over includes a whole charge at the next gateway. With many refusals, a "5 second" wait took 23 s (median). Now rounds overlap, limited to eight. That is safe because each round claims its own rows, exactly as two worker processes do.

### D-081: Keep asking after the failover
- A row in `gateway_refusals` follows every refusal up to ten minutes. If the gateway charges after we moved on, the normal reversal starts.
- This helps even without learning: until now, a late charge whose webhook got lost was found only by reconciliation, a day later.
- **Bad news counts at once, good news only after the last question.** A refusal is "kept" when the follow-up has ended.
- **A gateway can change.** If charges among its last 200 refusals are far more frequent than before (probability under 1 in 1,000 by chance, and at least 3), the older evidence is dropped and it starts from the longest wait again. Evidence older than 7 days does not count.
- **What the promise does not cover:** the bound is checked again and again while evidence arrives, and each look is another chance to be wrong. In a simulation with a gateway just above the limit, 100 looks accepted it at least once in 18.7% of the cases, against 5% for a single look. A stricter method for repeated looks exists (confidence sequences); it needs more refusals.

### D-082: Is this new?
I looked for it in documentation, papers and patents (13 searches, December 2026). **I did not find it publicly. That is not proof that nobody does it**; payment companies do not publish everything.

| What exists | How it differs |
| --- | --- |
| [Hyperswitch](https://docs.hyperswitch.io/) routes by each gateway's success rate | Learns where to send a payment, not when a refusal is final |
| [Razorpay](https://razorpay.com/docs/payments/payments/late-authorisation/handle/) documents late authorisation and lets a merchant capture or refund it | Repairs it afterwards, inside one gateway |
| [Razorpay's routing paper](https://arxiv.org/abs/2111.00783) predicts the success of each terminal from live results | Again where, not when |
| [Patent US20170213204A1](https://patents.google.com/patent/US20170213204A1/en) learns which gateway to switch to | Counts a missing answer as a failure, which is the case this project refuses to guess about |
| Guides on failover ([example](https://orchestrasolutions.com/payments-failover-routing/)) say: ask for the status before you try another gateway | We do that too. It does not help if the status itself changes later |

**The ideas behind it are old, and borrowed:** failure detectors that learn each server's timing ([phi accrual](https://pekko.apache.org/docs/pekko/1.0/typed/failure-detector.html)), and "no sale yet is not no sale" from advertising ([delayed conversions](https://proceedings.mlr.press/r15/vernade17a.html)). What I have not seen is their use to decide when a payment may move on.
