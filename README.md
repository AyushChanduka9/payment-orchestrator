# Payment orchestration engine

A merchant sends one payment request; the engine routes it to the gateway most likely to succeed, fails over only after an attempt is confirmed not charged, detects and reverses double charges, and explains every routing decision. All gateways are simulated; no real money or card data.

Full specification: [docs/SPEC.md](docs/SPEC.md). Design decisions: [docs/DECISIONS.md](docs/DECISIONS.md). Plain-language explainers: [docs/learn/](docs/learn/).

**Status:** Phase 3 (core flow, single gateway) of 10 complete. Failover and unknown-outcome resolution start in Phase 4.

## Prerequisites

- Docker Desktop (running)
- Node 22+ (pnpm comes through `corepack`, nothing to install)
- GNU make (`winget install ezwinports.make` on Windows)
- Any JDK to launch Gradle; the build downloads and uses Java 21 itself

## Commands

```
make up        # build and start Postgres, Redis, migrations, api, worker, simulator; waits until healthy
make test      # Java: format check + unit + Testcontainers tests; TypeScript: lint, type-check, tests
make down      # stop everything and delete the data volume
make fmt       # auto-format Java and TypeScript
make sim-hash  # run a simulator scenario headless; run twice to see identical hashes (see simulator/README.md)
make logs      # follow all logs
```

| Service | URL |
| --- | --- |
| payments-api | http://localhost:8080/actuator/health |
| payments-worker | http://localhost:8081/actuator/health |
| simulator | http://localhost:4000/health |
| Postgres / Redis | localhost:5432 / localhost:6379 (user, password, database: `payorch`) |

Metrics: `/actuator/prometheus` on both Java services.

## Layout

See the "Repo layout" section of the spec. Java modules are under `libs/` and `services/` (Gradle, Kotlin DSL); TypeScript apps are `simulator/` and (from Phase 7) `dashboard/`; SQL migrations are in `db/migrations/`.
