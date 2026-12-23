# Architecture

How the parts fit together and why. The full behaviour is in [SPEC.md](SPEC.md), each decision with its alternatives in [DECISIONS.md](DECISIONS.md).

## The parts

```
 Merchant                                        Operator's browser
    |  POST /v1/payments (Idempotency-Key)              |
    v                                                   v
 payments-api  <--------- admin API -------------  dashboard ----> Prometheus
    |   |  ^                                            |
    |   |  +------ signed webhooks ------+              | start scenarios
    |   |                                |              v
    |   +------ charge, status -------> gateways alpha, beta, gamma (simulator)
    |                                    ^
    |  state, ledger, outbox             | status checks, reversals, refunds
    v                                    |
 PostgreSQL <-------- jobs ------- payments-worker ----> merchant's webhook URL
    |  outbox                            ^  |
    +------------------------------------+  +--> queue (Redis Streams / SQS) --> back to the worker
 Redis: routing statistics and circuit breakers, shared by both services
```

| Part | Job | If it dies |
| --- | --- | --- |
| payments-api | Accept, route, charge, answer | The client retries with the same key; the worker finishes what was accepted |
| payments-worker | Everything that takes time: unknown outcomes, reversals, refunds, events, reconciliation, invariants | Nothing is lost; the jobs are rows in Postgres and wait |
| PostgreSQL | The only place where money state lives | New payments are refused; nothing half done remains |
| Redis | Makes routing smart and fast | Routing falls back to defaults; payments go on |
| Queue | Carries events to the webhook sender | Events wait in the outbox |
| simulator | Three gateways with controlled faults, and a record of what they really did | Same as real gateways being down |

## One payment

```
created -> routing -> attempt_pending --+-- succeeded -----------> captured -> refunded
              ^                         +-- declined / not charged -> routing, or failed
              |                         +-- no answer -> resolving
              +------- confirmed not charged ------------+   |
                                                             +-- charged ---------> captured
                                                             +-- deadline passed -> needs_review
```

1. **Accept.** One transaction stores the idempotency key and the payment. A repeat finds the key and gets the first answer.
2. **Route.** Read each gateway's recent results for this kind of payment, draw a plausible success rate for each (Thompson sampling), take the best, store why.
3. **Charge.** Commit the attempt first, then call the gateway with the attempt's id as its idempotency key. No transaction is open during the call.
   A clear "not charged" may have to stand for a while first, depending on that gateway's record ([learn/12](learn/12-trust.md)).
4. **Apply the outcome.** HTTP answer, webhook, status check and settlement file all go through one method, which locks the payment, decides, and writes state, ledger and event in one transaction.
5. **No answer?** The attempt is `unknown` and the worker asks the gateway until it knows. Until then there is no second attempt.

## Five ideas that carry the design

1. **A timeout is not a failure.** Failing over after one is how customers get charged twice. ([learn/04](learn/04-failure-semantics.md))
2. **One gate for every outcome.** News arrives twice, late and out of order. One place decides what it means, so there is one place to get right.
3. **State, ledger and event commit together.** There is no moment in which the books and the payment disagree, or in which a change happened that nobody hears about.
4. **The database enforces the rules too.** One active attempt per payment, balanced journals, no edits to the ledger, no refund above the capture. A bug in the code hits a wall.
5. **Do not trust yourself.** The invariant checker reads the books every minute, and reconciliation compares them with what the gateways say.

## Code

| Folder | Contains |
| --- | --- |
| `libs/core` | State machine and rules, no framework, no I/O |
| `libs/routing` | Strategies, sampling, breaker logic |
| `libs/engine` | Outcome gate, driver, ledger, repositories, metrics |
| `libs/gateway-adapters`, `libs/queue`, `libs/observability` | One outside thing each |
| `services/payments-api`, `services/payments-worker` | HTTP and jobs around the engine |
| `simulator`, `dashboard` (also the landing page and the pretend shop, D-077) | TypeScript |
| `infra/terraform` | `bootstrap` (stays) and `stack` (created and destroyed as one) |

## In AWS

```
 Internet, allowed addresses only
    | HTTPS
 Load balancer --- /v1/payments* --> payments-api (2 to 4 tasks)
    +------------ everything else -> dashboard (password)
                                     payments-worker (1 to 3), simulator (1), Prometheus (1)
 no way out to the internet:         RDS PostgreSQL, ElastiCache Redis
 AWS services used:                  SQS + dead-letter queue, Secrets Manager, ECR, CloudWatch
```

- Only the merchant API and the dashboard are reachable from outside. Admin paths are not forwarded.
- The database is migrated by a container that runs before each service starts. Only that container gets the owner's password; the services use a user that cannot change the ledger.
- Every secret is generated at deploy time. The services refuse to start with a published development key.
- An alarm goes off when an invariant is violated, and also when the checker falls silent.

Not production-ready in these ways, on purpose, to keep the cost down: one database copy, no NAT gateway, one Redis node, spot capacity. `keep_data = true` turns on the standby database, backups and deletion protection.
