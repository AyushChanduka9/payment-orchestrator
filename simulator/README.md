# Gateway simulator

Three invented payment gateways (**alpha**, **beta**, **gamma**) behaving like real ones, including their bad behaviour, plus a scenario runner and a ground-truth recorder. The engine's gateway adapters are written against this contract.

Everything random is derived from a **seed**, so runs are reproducible. State is in memory: a restart wipes charges and ground truth.

## How determinism works

Every random decision is `uniform(seed, gateway, method, reference#attempt, purpose)`: a hash, not a shared random stream. A charge's fate therefore depends only on **(seed, gateway, merchant `reference`, config in force)**, never on request order or concurrency. The same reference on a different gateway gets an independent draw, as it would in reality. If a request has no `reference`, the idempotency key is used.

Two clocks sit behind one interface:

| Clock                           | Used for                                                          | Reproducible?                                                                                                                                                                      |
| ------------------------------- | ----------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Virtual (`make sim-run`, tests) | headless runs: nothing sleeps, time moves when the runner says so | **Exactly**: identical ground-truth hash                                                                                                                                           |
| Real (the HTTP server)          | live demos, engine-in-the-loop benchmarks                         | Per-charge outcomes are deterministic for a given config version, but **which** charges see a config change depends on wall-clock timing, so real-time runs are not byte-identical |

## Gateway API (per gateway, under `/gateways/{alpha|beta|gamma}`)

| Endpoint                           | Behaviour                                                                                                                                                                                                                                                                                  |
| ---------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `POST /charges`                    | Header `Idempotency-Key` (required). Body: `amount_minor`, `currency`, `method` (`card`/`upi`/`netbanking`), `instrument` (card BIN, UPI handle `name@bank`, or bank code), `reference` (optional).                                                                                        |
| `GET /charges/{key}`               | The **true** state: `succeeded`, `declined`, `failed`, `pending`, or `404 not_found`. Includes charges whose response was lost.                                                                                                                                                            |
| `POST /refunds`                    | Header `Idempotency-Key`. Body `{charge_id, amount_minor}`. Partial refunds; total can never exceed the captured amount.                                                                                                                                                                   |
| `POST /voids`                      | Header `Idempotency-Key`. Body `{charge_id}`. Only on the UTC day of capture, only with no refunds.                                                                                                                                                                                        |
| `GET /settlements?date=YYYY-MM-DD` | CSV of what the gateway believes it captured, refunded and voided that UTC day.                                                                                                                                                                                                            |
| Webhooks (outbound)                | `POST {SIM_WEBHOOK_BASE_URL}/{gateway}/webhooks`, header `X-Signature: sha256=<HMAC-SHA256 of the raw body>`. Types: `charge.succeeded`, `charge.declined`, `charge.failed`, `refund.succeeded`, `void.succeeded`. Each has a unique `event_id`. Off unless `SIM_WEBHOOK_BASE_URL` is set. |

### Charge responses

| Situation                                            | What the client sees                                                              | True state afterwards                                                        |
| ---------------------------------------------------- | --------------------------------------------------------------------------------- | ---------------------------------------------------------------------------- |
| Success                                              | `201`, `status: succeeded`, `fee_minor`                                           | `succeeded`                                                                  |
| Hard decline                                         | `402`, `code`: `insufficient_funds`, `invalid_card` or `risk_block`               | `declined`                                                                   |
| Gateway error / bank outage                          | `502`/`503`, `code`: `gateway_error`, `service_unavailable` or `bank_unavailable` | `failed`                                                                     |
| Rate limited                                         | `429` + `Retry-After`                                                             | nothing recorded                                                             |
| Unsupported method                                   | `400 unsupported_method`                                                          | nothing recorded                                                             |
| Same key, different body                             | `422 idempotency_key_reused`                                                      | unchanged                                                                    |
| **Lost request** (`timeoutProb`)                     | no response (connection held then dropped, or reset)                              | `not_found`: **never charged**; a retry is a fresh attempt                   |
| **Ghost success** (`ghostProb`)                      | no response                                                                       | `succeeded`: **charged**. A retry with the same key returns the real success |
| **Late completion** (`lateCompletion`)               | no response                                                                       | `pending`, then `succeeded` after a delay; webhook only when it completes    |
| **Takes back a refusal** (`changesMind.refusedProb`) | `502`/`503`                                                                       | `failed`, then `succeeded` after a delay                                     |
| **Takes back "not found"** (`changesMind.lostProb`)  | no response                                                                       | `not_found`, then `succeeded` after a delay                                  |

Errors use the engine's format: `{"error": {"code", "message", "details"}}`.

### Behaviour settings (per gateway and per method, changeable live)

`supported`, `successRate`, `declineShare`, `latency {p50Ms, p99Ms}` (log-normal), `timeoutProb`, `ghostProb`, `lateCompletion {prob, delayMs{min,max}}`, `changesMind {refusedProb, lostProb, delay {p50Ms, p99Ms}}`, `statusApiErrorRate`, `fees {bps, fixedMinor}`, `rateLimit {rps, burst}`, `outageBanks[]`; per gateway: `webhook {enabled, delay, dropRate, dupRate, reorderWindowMs}`, `timeoutMode` (`hang`/`reset`), `timeoutHangMs`. `ghostProb + lateCompletion.prob + timeoutProb` must be at most 1 (they are mutually exclusive slices of one draw).

Banks are invented: UPI handle suffix or netbanking code in `ARKB, BRLN, CRST, DLTA, EMRD`; card networks `nimbus` (BIN starting 4, other) and `vertex` (5, 6).

## Test cards

An instrument with one of these names decides the outcome instead of chance (for UPI add a bank: `test_lost@arkb`). The fault hits the **first gateway that sees the `reference`**; every later one charges normally.

| Instrument      | First gateway                                              |
| --------------- | ---------------------------------------------------------- |
| `test_ok`       | succeeds                                                   |
| `test_declined` | `402 insufficient_funds`; so does every other gateway      |
| `test_down`     | `503`, not charged                                         |
| `test_lost`     | no response, not charged                                   |
| `test_ghost`    | charged, but the response and the webhook are lost         |
| `test_double`   | `429`, then charged anyway 6 seconds later, with a webhook |

For 30 seconds after a test charge, starting a scenario or resetting answers 409, so that the engine can still ask about it.

## Control API

| Endpoint                                                                      | Purpose                                                                                                                                            |
| ----------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------- |
| `GET /sim/scenarios`, `POST /sim/scenarios/{name}/start?seed=`                | Reset, load the scenario's starting config, schedule its timeline on the real clock (t=0 is now). Traffic comes from outside.                      |
| `POST /sim/scenarios/{name}/stop`, `POST /sim/reset?seed=`, `GET /sim/status` | Control                                                                                                                                            |
| `POST /sim/drive/{name}/start`, `POST /sim/drive/stop`, `GET /sim/drive`      | Scenario plus its payments, sent to `DRIVE_API_URL`. One run at a time; the others above answer 409 until every payment has settled                |
| `GET/PUT /sim/gateways/{gw}/config`                                           | Read or patch (deep merge, validated) a gateway's config live                                                                                      |
| `GET /sim/charges?reference=`                                                 | What really happened to one payment, what the client was told, and what the gateway still keeps                                                    |
| `GET /sim/ground-truth`                                                       | NDJSON, one record per charge: true state, decision, what the client got, latency, fee, refunds, void, and every webhook's planned and actual fate |
| `GET /sim/ground-truth/summary?windowSec=`                                    | Counts, observed success rates, per-window success per gateway, and the run `hash`                                                                 |

## Scenarios

Versioned JSON files in `bench/scenarios/`: `steady`, `degradation`, `flapping`, `bank-outage`, `ghost-storm`, `cost-tradeoff`. Each has a seed, a duration, starting config patches, a timeline of config changes (`patch` or `reset`) and a traffic profile.

## Reproduce the Phase 2 exit check

```
make sim-hash                      # degradation, seed 42
make sim-hash                      # same hash again
make sim-hash SEED=43              # different hash
make sim-run SCENARIO=steady SEED=1   # full summary
```
