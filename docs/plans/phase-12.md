# Phase 12 plan: trust-aware failover

**Status: approved by the owner on 2026-12-23, with the proposed choices below.**

**Question:** when a gateway says "this payment failed", how long until we may believe it?

**Today:** a clear refusal is believed at once, and "not found" once the attempt is 5 seconds old, for every gateway alike. If the gateway charges later anyway, the customer has paid twice until we reverse it. The Phase 9 benchmarks could not show this, because their gateways never take back a "no".

**This phase:** the engine records how often, and how late, each gateway turns a "no" into a charge. It waits as long as that gateway's record requires before trying another one.

**Exit:** on the real stack, with gateways that change their answer, the learned wait is compared with no wait and with two fixed waits, and the result is in `RESULTS.md` whether it wins or not. All existing tests and invariants still pass.

## 1. The decision, in simple terms

After every "no" we keep asking the gateway at fixed moments: **0, 2, 5, 10, 20 and 30 s** (the possible waits), then at 1, 3 and 10 minutes (follow-up only).

For each possible wait `w`:

- `n` = refusals that were followed to the end, plus all that flipped
- `k` = those that turned into a charge **after** `w`
- `bound` = 95% upper bound for the true share (Clopper-Pearson), not simply `k / n`

Choose the shortest `w` whose bound is within the risk limit. If none is, wait the longest (30 s) and record why.

**Why a bound:** 0 flips in 20 refusals does not mean "never". It only means "probably below 14%".

| Refusals followed | Flips after `w` | Can we promise "at most 1 in 200"? |
| --- | --- | --- |
| 100 | 0 | no, the bound is about 3% |
| 598 | 0 | yes, just |
| 598 | 1 | no, that needs about 950 |

**The limit is per failover, default 1 in 200.** With about 20 failovers per 1,000 payments, as in our steady scenario, that is about 1 in 10,000 payments. A limit of 1 in 10,000 *failovers* would need about 30,000 clean refusals per gateway, which is not realistic here.

## 2. Where it fits in the engine

**No new payment state.** While we doubt a "no", the attempt stays `unknown` and the payment stays `resolving`, exactly as after a timeout. So we keep these for free: one active attempt per payment, the resolver, webhooks, the 60 s deadline, and "a success during the wait simply captures".

1. A "no" arrives (response, webhook or status check). The one gate that applies outcomes asks the policy for the wait.
2. Wait 0: fail over at once, as today.
3. Otherwise: store when the wait ends. Another "no" in the meantime does not shorten it.
4. At the end, **ask once more**. Only a fresh "no" allows failover. No answer means keep asking; past the deadline, a human.
5. After the failover, keep following the old attempt. A late charge goes through the existing reversal path.

Step 5 helps even without learning: today, if the webhook of a late charge is lost, only reconciliation finds it.

**Never waits less than today.** The 5-second rule for "not found" stays as a floor.

Not affected: hard declines (they never fail over) and configuration errors (the gateway did not accept the request).

## 3. Pieces

| Piece | Where | What |
| --- | --- | --- |
| `FinalityPolicy`, `BinomialBound` | `libs/core` | pure Java: evidence and limit in, wait and reason out |
| Migration `V11` | `db/migrations` | `gateway_refusals`: one row per "no" with the wait, the evidence used, the follow-up and any flip; risk limit per merchant |
| `FinalityEvidence` | `libs/engine` | counts per gateway and kind of "no" (`refused`, `not_found`), cached for 5 s |
| Outcome applier, resolver | existing | the wait and the last question |
| `RefusalFollowUpJob` | worker | the later questions, claimed with `SKIP LOCKED` like the other jobs |
| Simulator | `simulator` | new fault `changesMind`: share of refused and lost charges that go through later, and how late |
| API and dashboard | existing | the reason on the payment page; one "can this gateway's no be trusted?" panel |

**Setting:** `FAILOVER_WAIT=off | fixed | learned`. It stays `off` until the benchmark is done, so every existing test and result keeps its meaning. Then we decide the default together.

**No new dependency.** The bound needs about 40 lines, checked against published values.

## 4. When a gateway changes

- **It gets worse:** a flip counts at once, a clean refusal only after 10 minutes. Bad news travels faster than good news.
- **Suddenly much worse:** if flips among the last 200 refusals are far more common than its history says, the old history is dropped and it counts as new.
- **A new gateway:** no evidence, so the longest wait.
- **Old evidence:** only the last 7 days count.

## 5. Tests first

1. **Policy, pure:** bound against known values; more flips never shorten the wait; more clean refusals never lengthen it; no evidence means the longest wait.
2. **Is the promise kept?** Thousands of simulated gateways with a known flip rate: how often does the chosen wait break the limit? Must be about 5% or less, with a fixed seed. Checking over and over as data arrives weakens the promise, so that is measured too.
3. **Engine, real Postgres:** success during the wait captures with no second attempt; a second "no" does not shorten it; no failover without a fresh "no"; a crash during the wait; two workers at once; a late charge with a lost webhook is found and reversed.
4. **Property test:** the 1,000 random histories also run with waits on.
5. **Planted bugs:** skip the last question; let a second "no" end the wait. Both must be caught.
6. **Simulator:** `changesMind` off gives results identical to today's for the same seed.

## 6. Benchmark

New scenario `change-of-mind`. Each gateway is first choice for one payment method, so that all three collect evidence:

- **Alpha** never takes back a "no".
- **Beta** does so sometimes, within seconds.
- **Gamma** does so rarely, but late.
- Halfway through, Alpha starts doing it too.

Compared: no wait, 5 s, 30 s, learned. Three seeds each, about two hours unattended. The run uses a 1-minute follow-up instead of 10, and the results will say so.

**Reported per gateway:** real double charges per 1,000 failovers (from the simulator's truth), added wait (median, p95), final success rate, reversals, and how long learning took.

**What I expect, to be checked:** 30 s for everybody is about as safe or safer. The learned wait should win on waiting time at the trustworthy gateway, and should lose while it knows little.

## 7. What it cannot do

- See a charge that arrives after the follow-up ends and is never reported.
- Promise anything about a gateway that changes its behaviour tomorrow.
- Say what waiting costs in lost customers. We measure the wait, not people leaving.
- Show how real gateways behave. The flip rates are invented, and the results must say so.

## 8. Claims

Before anything on the website or resume says that this is unusual, a wider search (papers, patents, vendor documentation) goes into `DECISIONS.md` with links. The wording is "I did not find this publicly", never "first" or "nobody has done it".

## 9. Order of work

Each step is its own commit with green tests.

1. Simulator fault and scenario
2. Policy and bound
3. Storage, wait and last question
4. Follow-up job and evidence
5. API, dashboard, demo
6. Benchmark, `RESULTS.md`, `docs/learn/12-trust.md`, decisions from D-079, interview story

## Change to the spec's rules

In "Retry and failover policy", a soft, definite failure now fails over "immediately, or after the wait of the failover policy if one is set". The central rule does not change.

## Choices to approve

| Choice | Proposed | Alternative |
| --- | --- | --- |
| Even the longest wait is not safe enough | fail over after 30 s and flag it; a double charge is still found and reversed | never fail over for that gateway: safer, more lost sales |
| Too little evidence | longest wait | 5 s: faster, but a guess |
| Risk limit | 1 in 200 failovers | stricter needs far more data |

## Not in this phase

Trust as part of the routing score, learning per bank, modelling customers who leave, real providers.
