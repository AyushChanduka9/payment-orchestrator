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
- **Pending:** final chart of accounts proposed before Phase 6; then SPEC update.

### D-015: UUIDv7 generated by our own small, tested generator in `libs/core`
- No library; about 30 lines, easy to explain, unit-tested for ordering and format. Built in Phase 3.

### D-016: Trace backend
- Leaning towards Grafana Tempo, since Grafana is already in the stack. **Decide in Phase 7.**
