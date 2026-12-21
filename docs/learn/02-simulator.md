# Phase 2: The gateway simulator (plain-language explainer)

## What was built

A separate service that pretends to be three payment gateways (alpha, beta, gamma) and misbehaves on purpose: it declines, errors, slows down, loses responses, charges people without telling the caller, sends webhooks late, twice or never, and has outages for individual banks. A scenario runner changes its behaviour over time (a gateway degrading at minute 3 and recovering at minute 6), and a ground-truth recorder keeps the real story of every charge.

The engine we build later is judged against this. If the simulator is unrealistic or unrepeatable, every benchmark is worthless, so most of this phase is about **repeatability** and **honesty**.

## Why it works the way it does

**The "ghost success".** The scariest real-world case: you call the gateway, it charges the customer, then the response is lost. You see a timeout. A naive retry on another gateway charges the customer twice. The simulator makes this a first-class behaviour (`ghostProb`), and its status API (`GET /charges/{key}`) tells the truth about it. That truth is how the engine will later tell "charged" from "not charged".

**A lost request is not a ghost.** Sometimes the request never arrived: no charge exists, and the status API says `not_found`. To the caller both look like a timeout. Only the status check tells them apart. That is exactly why the engine may only fail over after confirmation.

**Reproducibility without a shared random stream.** If the simulator drew numbers from one seeded stream, the numbers would be handed out in the order requests arrive, and concurrency changes that order. Instead, each decision is a hash of *what it is about*: seed, gateway, the merchant's order reference, and the purpose ("is this a ghost?", "how slow?"). The answer is fixed no matter when it is asked. Same inputs, same fate.

**Two clocks.** In *virtual time* nothing sleeps: the runner jumps the clock forward, so a 10-minute scenario with 12,000 payments runs in about two seconds, and two runs are identical down to the last byte. We prove it by hashing the whole ground truth. In *real time* (live demos, benchmarks with the engine) the answer for each charge is still fixed, but which charges happen to be processed after a config change depends on timing. So real-time runs match statistically, not exactly. We say so in the docs instead of overclaiming.

**Failure modes are slices of one dice roll.** Ghost, late and lost are consecutive bands of a single draw. A charge is exactly one of them, and the observed percentages equal the configured ones.

## What could go wrong

- **An unrealistic simulator makes impressive but meaningless benchmarks.** It has no correlated outages beyond what scenarios script, and latency is a clean log-normal. `RESULTS.md` must state these limits.
- **Virtual-time determinism is not a promise about real-time runs** (above).
- **Floating-point maths** (log, cos in the latency formula) could in principle differ between machines; V8 ships its own implementations, so we expect identical hashes everywhere, but that is only verified on this machine so far.
- **Stable references are required.** If a future traffic generator uses random references, runs stop being comparable.

## How to check it yourself

1. `make sim-hash` twice: the same 64-character hash. `make sim-hash SEED=43`: a different one.
2. `make sim-run SCENARIO=degradation` and look at `windows.alpha`: its success rate is about 96%, drops to about 33% between 200 s and 400 s, and returns to about 95%.
3. `make up`, then `curl -X POST localhost:4000/sim/scenarios/degradation/start`, send a charge to `localhost:4000/gateways/alpha/charges`, and read `localhost:4000/sim/ground-truth`.
4. `make test` runs 79 simulator tests, including the exit-check test that runs `degradation` twice.
