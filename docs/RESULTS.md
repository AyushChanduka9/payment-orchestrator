# Results

Every number here was measured, by one command, from committed code. The raw files are in [bench/results/phase9](../bench/results/phase9), and `python bench/report.py --write` makes the tables from them.

**Hardware:** one laptop. Intel Core i7-1355U (10 cores, 12 threads), Windows 11, Docker Desktop with 12 CPUs and 7.6 GB. The load generator, both services, Postgres, Redis and the simulated gateways all share it. Nothing here was measured in AWS.

**Two commits:** sections 5 to 8 were measured before the cloud work (merchant webhooks, restricted database user), sections 1 to 4 after it. Each table names its commit.

**To repeat everything:** `make bench`, about three hours. Timing-dependent numbers will differ a little. How each measurement works and what it cannot say: [D-066](DECISIONS.md).

**In short**

- While one gateway is failing, live routing keeps success at about 95%, where fixed routing falls to about 65%. When nothing is wrong, it gains nothing.
- Traffic starts leaving the bad gateway within 10 to 15 seconds.
- 283,782 payments in ten scenario runs, about 5,600 of them with an uncertain charge: no invariant violation.
- 100 payments a second for five minutes with a p99 of 210 ms of our own time. **The planned 100 ms was not reached.**
- **Routing stays under 5 ms at p99 only at 40 payments a second**, not at higher load.

## 1. Does smart routing help when a gateway goes bad?

Gateway alpha approves only 35% of payments between second 200 and second 400, and 10% of its calls time out. Three seeds.

<!-- degradation -->
| Seed | Strategy | Success while alpha is bad | First try | Failovers / 1,000 | p95 seconds to a verdict | Success before and after |
| --- | --- | --- | --- | --- | --- | --- |
| 42 | static | 65.75% | 32.08% | 354.6 | 22.59 | 97.57% |
| 42 | success-rate | 95.51% | 91.81% | 40.0 | 0.67 | 97.27% |
| 42 | cost-aware | 96.00% | 93.04% | 33.3 | 0.7 | 97.19% |
| 43 | static | 64.01% | 31.80% | 341.9 | 24.31 | 97.43% |
| 43 | success-rate | 95.06% | 91.41% | 41.1 | 0.68 | 97.38% |
| 43 | cost-aware | 96.18% | 93.28% | 32.6 | 0.69 | 97.06% |
| 44 | static | 64.59% | 32.46% | 340.0 | 28.44 | 97.89% |
| 44 | success-rate | 94.53% | 91.06% | 38.3 | 0.66 | 97.69% |
| 44 | cost-aware | 95.71% | 92.96% | 31.1 | 0.67 | 97.45% |

`python bench/compare-strategies.py`, commit `b101f1d`, 2026-12-22
<!-- /degradation -->

Fixed routing loses about a third of its payments while alpha is bad. Both live strategies lose about 5%, and they also need about a ninth of the failovers. Waiting is the other difference: with fixed routing, one payment in twenty takes over 20 seconds to get a verdict, because many calls to alpha time out and must be checked first.

Outside the bad period the fixed order is as good or slightly better in every seed (by 0.05 to 0.44 points). It happens to put the best gateway first, and live routing spends a few payments on trying the others.

## 2. How fast does traffic move?

Alpha's share of new payments over the last 10 seconds, so no value can be below 10.

<!-- recovery -->
| Seed | Strategy | Alpha's normal share | s until halved | s until below 10% | s until half is back | s until 80% is back |
| --- | --- | --- | --- | --- | --- | --- |
| 42 | static | 100% | never | never | 10 | 10 |
| 42 | success-rate | 88% | 11.0 | 16.0 | 31.5 | 62.0 |
| 42 | cost-aware | 39% | 10 | 10 | 51.5 | 55.0 |
| 43 | static | 100% | never | never | 10 | 10 |
| 43 | success-rate | 95% | 10.5 | 16.0 | 81.5 | 86.0 |
| 43 | cost-aware | 56% | 10 | 10.5 | 53.0 | 59.0 |
| 44 | static | 100% | never | never | 10 | 10 |
| 44 | success-rate | 92% | 14.5 | 22.0 | 27.5 | 60.5 |
| 44 | cost-aware | 45% | 11.5 | 17.5 | 24.0 | 43.5 |

`python bench/compare-strategies.py`, commit `b101f1d`, 2026-12-22
<!-- /recovery -->

Success-rate routing halves alpha's share in 11 to 15 seconds and takes 16 to 22 seconds to fall below 10%. Coming back is slower and varies a lot (28 to 82 seconds until half is back). That is intended: a gateway that just failed is tried with a few payments first. Fixed routing never moves; its "10" only says that alpha had all the traffic all along.

Cost-aware sends alpha less to begin with, so its times are not directly comparable.

## 3. All scenarios

<!-- strategies -->
| Scenario | Seed | Strategy | Payments | Success | First try | Fee per success (paise) | Failovers / 1,000 | Violations |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| steady | 42 | static | 6114 | 97.61% | 95.80% | 3521.3 | 19.3 | 0 |
| steady | 42 | success-rate | 6114 | 97.66% | 95.73% | 3516.1 | 20.4 | 0 |
| steady | 42 | cost-aware | 6114 | 96.86% | 94.98% | 3449.4 | 20.0 | 0 |
| degradation | 42 | static | 12152 | 86.96% | 74.60% | 3460.7 | 130.3 | 0 |
| degradation | 42 | success-rate | 12152 | 96.68% | 94.26% | 3419.0 | 25.9 | 0 |
| degradation | 42 | cost-aware | 12152 | 96.79% | 94.46% | 3449.4 | 25.0 | 0 |
| degradation | 43 | static | 12053 | 86.05% | 74.11% | 3492.1 | 126.5 | 0 |
| degradation | 43 | success-rate | 12053 | 96.59% | 94.43% | 3447.3 | 23.9 | 0 |
| degradation | 43 | cost-aware | 12053 | 96.76% | 94.57% | 3471.6 | 23.6 | 0 |
| degradation | 44 | static | 11871 | 86.97% | 75.32% | 3456.6 | 123.2 | 0 |
| degradation | 44 | success-rate | 11871 | 96.66% | 94.32% | 3408.9 | 25.1 | 0 |
| degradation | 44 | cost-aware | 11871 | 96.88% | 94.75% | 3432.3 | 23.7 | 0 |
| flapping | 42 | static | 12152 | 97.12% | 95.84% | 3476.8 | 21.1 | 0 |
| flapping | 42 | success-rate | 12152 | 97.05% | 95.22% | 3490.3 | 21.1 | 0 |
| flapping | 42 | cost-aware | 12152 | 96.43% | 93.89% | 3510.3 | 27.2 | 0 |
| bank-outage | 42 | static | 12152 | 93.75% | 92.22% | 3589.3 | 34.1 | 0 |
| bank-outage | 42 | success-rate | 12152 | 93.78% | 92.23% | 3587.2 | 37.1 | 0 |
| bank-outage | 42 | cost-aware | 12152 | 93.57% | 91.84% | 3582.9 | 37.5 | 0 |
| ghost-storm | 42 | static | 10170 | 97.58% | 95.83% | 3482.4 | 18.7 | 0 |
| ghost-storm | 42 | success-rate | 10170 | 97.58% | 95.75% | 3479.1 | 19.4 | 0 |
| ghost-storm | 42 | cost-aware | 10170 | 97.28% | 95.25% | 3417.4 | 21.1 | 0 |
| cost-tradeoff | 42 | static | 5961 | 98.46% | 97.17% | 2376.4 | 14.1 | 0 |
| cost-tradeoff | 42 | success-rate | 5961 | 98.36% | 97.03% | 2331.5 | 14.3 | 0 |
| cost-tradeoff | 42 | cost-aware | 5961 | 98.14% | 96.69% | 2248.7 | 15.4 | 0 |
| cost-tradeoff | 43 | static | 5938 | 98.08% | 96.88% | 2366.5 | 12.6 | 0 |
| cost-tradeoff | 43 | success-rate | 5938 | 98.18% | 96.92% | 2342.4 | 13.5 | 0 |
| cost-tradeoff | 43 | cost-aware | 5938 | 97.47% | 96.09% | 2143.4 | 14.8 | 0 |
| cost-tradeoff | 44 | static | 6031 | 98.26% | 97.00% | 2383.3 | 13.4 | 0 |
| cost-tradeoff | 44 | success-rate | 6031 | 98.19% | 96.87% | 2327.0 | 14.1 | 0 |
| cost-tradeoff | 44 | cost-aware | 6031 | 97.99% | 96.34% | 2207.5 | 16.9 | 0 |

`python bench/compare-strategies.py`, commit `b101f1d`, 2026-12-22
<!-- /strategies -->

- **Live routing helps in one of the six scenarios: degradation.** In steady, flapping, bank-outage and ghost-storm, static and success-rate are within 0.1 points of each other. With one seed each, that is no difference.
- **In flapping, the fixed order is lucky.** The unstable gateway is beta, and the fixed order starts with alpha. The live strategies only try to avoid a problem that static hardly meets.
- **In bank-outage, one bank fails at every gateway**, so there is nowhere better to go.
- **Cost-aware is cheaper, but probably not worth it here.** In cost-tradeoff it pays 4% to 9% less per success than success-rate, and loses 0.2 to 0.7 points of success. The saving is about 0.1% to 0.2% of the volume, less than the sales it loses. In flapping it was worst on both counts.
- **How much is noise?** An earlier, discarded run of steady with the same seed gave success-rate 97.43% instead of 97.66%. Differences of a few tenths mean little.

**About the runs:** a first comparison was stopped and thrown away, because other heavy work on the laptop made the engine refuse some payments. This one is complete, on a quiet machine. One request in it failed on the client's side (degradation, seed 44, success-rate). Its cause was not recorded; the number of payments equals that of the other two strategies, so the payment itself was not lost.

## 4. Is the money right?

An unwanted charge is one that a gateway made on an attempt we had already given up on.

<!-- money -->
| Scenario | Seed | Payments (3 strategies) | Uncertain charges / 1,000 | Unwanted charges found | of these reversed | Left for a human | Invariant violations |
| --- | --- | --- | --- | --- | --- | --- | --- |
| steady | 42 | 18342 | 8.8 | 0 | 0 | 0 | 0 |
| degradation | 42 | 36456 | 29.9 | 0 | 0 | 0 | 0 |
| degradation | 43 | 36159 | 31.2 | 0 | 0 | 0 | 0 |
| degradation | 44 | 35613 | 29.7 | 0 | 0 | 0 | 0 |
| flapping | 42 | 36456 | 9.7 | 0 | 0 | 0 | 0 |
| bank-outage | 42 | 36456 | 31.6 | 0 | 0 | 0 | 0 |
| ghost-storm | 42 | 30510 | 9.4 | 0 | 0 | 0 | 0 |
| cost-tradeoff | 42 | 17883 | 6.8 | 0 | 0 | 0 | 0 |
| cost-tradeoff | 43 | 17814 | 6.4 | 0 | 0 | 0 | 0 |
| cost-tradeoff | 44 | 18093 | 6.0 | 0 | 0 | 0 | 0 |

`python bench/compare-strategies.py`, commit `b101f1d`, 2026-12-22
<!-- /money -->

No customer paid twice or paid a wrong amount in any run, compared with what the simulator says really happened. **No reversal was needed either, and that needs explaining.** An uncertain charge is one whose answer never came. The engine asks until the gateway gives a clear answer, and only then tries another. The simulated gateways always tell the truth when asked, so waiting is enough.

These runs therefore show that double charges are *avoided*. They do not show that they are *reversed*. `scripts/e2e-phase4.sh` tests that with a gateway that refuses a charge and makes it later anyway: the customer is charged twice, and the engine finds it, reverses it and books it. That is one forced case plus the automated tests, not a measured rate.

## 5. How many payments per second?

"ms" is our own time: the whole request minus the 50 ms the gateways take. Each step lasts 30 seconds after three minutes of warm-up.

<!-- steps -->
| Payments/s | p50 ms | p95 ms | p99 ms | p99 < 100 | p99 < 250 | API CPU % | Postgres CPU % |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 40 | 47.5 | 86.1 | 108.9 | no | yes | 101 | 80 |
| 60 | 60.1 | 131.5 | 183.5 | no | yes | 155 | 115 |
| 80 | 65.4 | 126.5 | 226.6 | no | yes | 211 | 166 |
| 100 | 68.6 | 139.0 | 183.3 | no | yes | 277 | 219 |
| 120 | 61.0 | 94.8 | 149.6 | no | yes | 295 | 236 |
| 140 | 93.9 | 389.2 | 545.4 | no | no | 301 | 307 |

`python bench/load-test.py steps`, commit `37121a3`, 2026-12-22
<!-- /steps -->

**The planned target, p99 under 100 ms, was never met, not even at 40 payments a second.** A weaker target, p99 under 250 ms, holds up to 120 a second and breaks at 140. The p99 does not rise evenly with the load (it was lower at 120 than at 80), so with 30 seconds per step the single values are rough; what is solid is the break after 120.

The reason is not one slow query. A payment takes about 15 small transactions, and everything shares one laptop. A larger connection pool, less tracing and more threads were all tried and changed little ([D-065](DECISIONS.md)). Turning off the wait for the disk (`synchronous_commit`) was not tried, because it could lose a confirmed payment.

For five minutes:

<!-- hold -->
| Payments/s | Minutes | Sent | p50 ms | p95 ms | p99 ms | Failed | Refused | Invariant violations |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 100 | 5 | 30001 | 70.6 | 138.0 | 209.5 | 0 | 0 | 0 |

`python bench/load-test.py hold --rate 100`, commit `37121a3`, 2026-12-22
<!-- /hold -->

## 6. How long does a routing decision take?

The goal was under 5 ms for 99% of decisions.

<!-- routing -->
| Payments/s | Decisions | Mean ms | Under 3 ms | Under 5 ms | Under 10 ms | p99 under 5 ms |
| --- | --- | --- | --- | --- | --- | --- |
| 40 | 1201 | 1.492 | 94.4% | 99.6% | 100.0% | yes |
| 60 | 1800 | 1.716 | 89.6% | 98.9% | 100.0% | **no** |
| 80 | 2400 | 1.862 | 91.3% | 98.2% | 99.9% | **no** |
| 100 | 3001 | 2.057 | 85.3% | 96.4% | 99.7% | **no** |
| 120 | 3600 | 1.896 | 90.0% | 97.8% | 99.7% | **no** |
| 140 | 4201 | 3.18 | 64.1% | 85.7% | 97.8% | **no** |

`python bench/load-test.py steps`, commit `37121a3`, 2026-12-22
<!-- /routing -->

**The goal is met only at 40 payments a second.** At 60 it is missed narrowly, and at higher load clearly. A decision includes reading the live numbers from Redis. The likely cause of the growth is waiting for that answer and for a free CPU on the shared laptop, but the parts were not timed separately.

## 7. What happens when too much comes in?

<!-- overload -->
| Variant | Offered/s | Sent | Refused with 503 | Failed | Client could not send | p50 ms | p99 ms |
| --- | --- | --- | --- | --- | --- | --- | --- |
| no early refusal | 250 | 8588 | 0 | 10 | 2662 | 7699.6 | 24709.4 |
| early refusal | 250 | 11251 | 3672 | 0 | 0 | 440.8 | 1238.5 |

`python bench/load-test.py overload --rate 250`, commit `37121a3`, 2026-12-22
<!-- /overload -->

Without early refusal every request joins the queue, so half of them wait longer than seven seconds, some fail, and the client cannot even send them all. With it, about a third get an immediate 503 with `Retry-After`, nothing fails, and the typical accepted payment is about 17 times faster. A refused request has touched nothing, so it can be repeated safely with the same idempotency key.

## 8. What do the safety and the tracing cost?

<!-- costs -->
Median of three runs at 80/s (lowest to highest):

| Variant | p50 ms | p99 ms | API CPU % | Postgres CPU % |
| --- | --- | --- | --- | --- |
| normal | 69 (66 to 75) | 164 (128 to 198) | 257 (249 to 258) | 205 (194 to 231) |
| no ledger triggers | 67 (65 to 83) | 189 (150 to 318) | 258 (257 to 263) | 197 (189 to 205) |
| no tracing agent | 63 (60 to 65) | 128 (109 to 150) | 221 (221 to 235) | 205 (202 to 210) |
| traces exported to Tempo | 68 (67 to 69) | 191 (156 to 212) | 264 (263 to 264) | 216 (201 to 224) |

`python bench/load-test.py costs --rate 80`, commit `37121a3`, 2026-12-22
<!-- /costs -->

The ledger triggers cost nothing that can be measured here: the ranges overlap. The tracing agent costs roughly a seventh of the API's CPU. Its effect on the median time is a few milliseconds, close to the difference between two identical runs.
