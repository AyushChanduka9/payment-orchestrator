# Phase 1: Foundations (plain-language explainer)

## What was built

An empty but fully wired project. No payment logic yet; the point is that everything the later phases stand on works and is tested.

- A **Gradle multi-module build** with five libraries (`core`, `routing`, `gateway-adapters`, `queue`, `observability`) and two Spring Boot services (`payments-api`, `payments-worker`).
- A **Postgres + Redis + services stack** you start with one command (`make up`).
- A **migration pipeline**: SQL files in `db/migrations/` applied by Flyway.
- A **simulator service** (TypeScript) that so far only answers `/health`.
- **Observability basics**: health endpoints, Prometheus metrics, JSON logs, an OpenTelemetry agent that stamps log lines with a trace id.
- **Tests and CI**: unit tests, Testcontainers tests that boot each service against real Postgres and Redis, and a GitHub Actions workflow.

## Why it works the way it does

**Why migrations are a separate step.** If every API instance ran migrations at startup, two instances starting together would fight over the schema, and a bad migration would take the service down mid-deploy. Instead, one job applies the migration first and the services start only if it succeeded. Locally that job is the `migrate` container; in the cloud it is a pipeline step.

**Why `core` and `routing` are plain Java.** The rules that protect money (state machine, scoring) should be testable without a database or Spring. A test fails the build if Spring ever sneaks into those modules.

**Why `test` and `integrationTest` are different.** Unit tests take seconds. Tests that start Docker containers take much longer. Keeping them separate keeps the edit-test loop fast, while `check` (and CI) runs both.

**Why virtual threads are on.** A payment spends most of its time waiting on a slow gateway. With one cheap virtual thread per request, thousands of waiting requests cost almost nothing, with no thread pool to tune.

**Why `payment_id` and `attempt_id` go through `LogContext`.** Logging libraries carry a per-thread map (the MDC) that gets attached to every log line. `LogContext` fills it and, importantly, always restores it afterwards, so one payment's id never leaks onto the next job running on the same thread.

## What could go wrong (and what we saw)

- **Cold-start timeouts.** A strict 500 ms Redis timeout made the first health check fail, because the first connection is slow. Lesson: timeouts must be explicit, but tuned from measurements, not guessed (D-009).
- **Version drift.** Java 25 on the laptop broke old Gradle versions; the Gradle toolchain keeps builds on Java 21 regardless of what is installed (D-003, D-005).
- **Docker networking.** The Gradle wrapper could not download itself inside the Docker build while `curl` could; using the official Gradle image avoided it (D-005). Environment problems like this are normal; the fix is to record them, not to hide them.
- **A green health endpoint proves little.** `/actuator/health` here checks Postgres and Redis connectivity, not that payments work. Real correctness checks start in Phase 3.

## How to check it yourself

1. `make up`, then open the three health URLs from the README.
2. `docker compose logs payments-api` shows one JSON object per line, with `trace_id`.
3. `docker compose exec postgres psql -U payorch -d payorch -c "select * from flyway_schema_history"` shows migration 1.
4. `make test` runs everything.
