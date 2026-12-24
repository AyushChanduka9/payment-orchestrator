# Payment orchestration engine

A merchant sends one payment request; the engine routes it to the gateway most likely to succeed, fails over only after an attempt is confirmed not charged, detects and reverses double charges, and explains every routing decision. All gateways are simulated; no real money or card data.

**Measured on one laptop** ([all results](docs/RESULTS.md), including the goals it missed):

- While one gateway is failing, live routing keeps payment success at about **95%**, against **65%** with a fixed order.
- **283,782 simulated payments** through ten failure and normal scenario runs, checked against what the gateways really did: **no double charge, no wrong amount**.
- **100 payments a second** for five minutes, p99 210 ms without the gateway's own time. The goal was 100 ms.
- When gateways take back a "no" and charge after all, **learning how long each gateway's "no" must stand** cuts double charges from 36.1 to 0.5 per 1,000 failovers. Always waiting 30 seconds is even safer, but slower for gateways that keep their word.

**Read more:** [architecture](docs/ARCHITECTURE.md) · [results](docs/RESULTS.md) · [design decisions](docs/DECISIONS.md) · [specification](docs/SPEC.md) · [demo script](docs/DEMO.md) · [AWS](docs/DEPLOY.md) · [plain-language explainers](docs/learn/)

**Built with:** Java 21, Spring Boot 3, PostgreSQL, Redis, TypeScript, Next.js, Terraform, AWS (ECS Fargate, RDS, SQS), Prometheus, OpenTelemetry, Testcontainers, k6.

**Status:** all twelve phases are built. The AWS stack passes every check that is possible without an account; it has not been deployed yet.

## Prerequisites

- Docker Desktop (running)
- Node 22+ (pnpm comes through `corepack`, nothing to install)
- GNU make (`winget install ezwinports.make` on Windows)
- Any JDK to launch Gradle; the build downloads and uses Java 21 itself

## Commands

```
make up        # build and start Postgres, Redis, migrations, api, worker, simulator; waits until healthy
make test      # Java: format check + unit + Testcontainers tests; TypeScript: lint, type-check, tests
make up-observability  # the same plus the website and dashboard, Prometheus, Tempo and Grafana
make down      # stop everything and delete the data volume
make invariants  # check every correctness rule on the running stack, also against what the gateways really did
make bench     # every number in docs/RESULTS.md, about 3 hours
make infra-check  # check the Terraform code; needs no AWS account
make up-cloud / make down-cloud  # create / destroy the AWS stack; costs money, see docs/DEPLOY.md
python bench/failover-wait.py  # how long should a gateway's "no" stand? about 3.5 hours
make chaos     # kill processes, lose answers, restart Redis: seven tests on a throwaway stack
make fmt       # auto-format Java and TypeScript
make sim-hash  # run a simulator scenario headless; run twice to see identical hashes (see simulator/README.md)
make logs      # follow all logs
```

| Service | URL |
| --- | --- |
| payments-api | http://localhost:8080/actuator/health |
| payments-worker | http://localhost:8081/actuator/health |
| simulator | http://localhost:4000/health |
| website, checkout and dashboard (with `up-observability`) | http://localhost:3000 |
| Grafana (with `up-observability`) | http://localhost:3001 |
| Postgres / Redis | localhost:5432 / localhost:6379 (user, password, database: `payorch`) |

Metrics: `/actuator/prometheus` on both Java services. All ports are reachable from this machine only.

## See it work

1. `make up-observability`, then open http://localhost:3000/checkout. Pick what should go wrong, pay, and compare what the engine did with what the gateways really charged. `python scripts/e2e-checkout.py` does it with every card.
2. Open http://localhost:3000/live and press **Start the demo**. At 45 seconds gateway alpha starts failing; watch its traffic move to beta, and come back after alpha recovers at 100 seconds.
3. Open **Payments** and pick one with two attempts to see why it was routed that way.
4. `python scripts/compare-truth.py` compares that run, charge by charge, with what really happened at the gateways.

## Layout

See the "Repo layout" section of the spec. Java modules are under `libs/` and `services/` (Gradle, Kotlin DSL); TypeScript apps are `simulator/` and `dashboard/`; SQL migrations are in `db/migrations/`.
