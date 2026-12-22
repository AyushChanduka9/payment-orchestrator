# Phase 9 plan: benchmarks

Approved in advance by the owner. **Exit (from the spec):** every number is reproducible from a documented command.

## 1. First: refuse early when overloaded (known weakness, D-053)
When requests queue for database connections, new payments get `503` with `Retry-After` before anything is stored or charged. Payments already accepted keep going. Tests first.

## 2. Strategy comparison (`bench/compare-strategies.py`)
- The same seeded scenario for static, success-rate and cost-aware. The simulator decides each charge from (seed, gateway, reference), so the three strategies face the same customers and the same luck.
- All six scenarios, and three seeds for the two that matter most (degradation, cost-tradeoff): one seed can be luck.
- Three stacks side by side with Postgres in memory (tmpfs). This is allowed here because success rate and cost do not depend on disk speed; latency does and is measured separately.
- Per run: success rate, success rate during the degradation, fee per captured payment, failovers per 1,000, invariant check.
- **Recovery** comes from the same runs: when alpha's share falls below half of its normal level after the event, and when it is back.

## 3. Load (`bench/load-test.py`, k6 in Docker)
- One stack, nothing else running, Postgres on disk. Fixed gateway delay, so our own time is visible.
- Step up the arrival rate (open model: requests arrive whether or not we keep up), find the highest rate that meets the target: p99 of our own time under 100 ms, no errors. Then hold that rate for 5 minutes.
- Routing overhead at that load from `routing_latency_seconds`.
- What happens above the limit: with shedding.
- Cost of tracing and of the ledger triggers at a fixed rate.

## 4. Report
`docs/RESULTS.md`, tables printed by `bench/report.py` from the raw files in `bench/results/phase9/`, with commit, seed, hardware and command. Results that look bad are included.
