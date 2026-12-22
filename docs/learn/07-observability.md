# Phase 7 in plain language: seeing what the engine does

## Three tools, three questions

| Tool | Question | Example |
| --- | --- | --- |
| Metrics | How is the *whole system* doing? | "Alpha gets 0% of the traffic right now" |
| Traces | What happened to *one payment*, step by step, and how long did each step take? | "Alpha timed out, a status check settled it, then beta charged" |
| Logs | What exactly did the code say at that moment? | The error message |

A metric is only a number that grows: "captured payments so far". Prometheus reads all of them every 2 seconds and stores the history. That is cheap, however many payments there are, because it never stores single payments. That is also why **a payment id must never be a metric label**: every new label value is a new series to keep forever.

## Count after the commit

Where do you add 1 to "captured payments"? The obvious place is next to the database update. But a transaction can still fail and roll back after that line, and then the metric counts a payment that never happened. So we count only after the commit succeeded.

The opposite mistake is still possible: a crash right after the commit loses one count. That is acceptable. Metrics are for watching; the ledger is for truth.

## One trace, although three programs work on it

A trace is a tree of steps ("spans"). Inside one request this is easy. But our payment may be finished a minute later by the worker, or by a webhook. Those know nothing about the original request.

So we save the trace's address in the payment row. Whoever continues the payment later picks it up and adds to the same tree. Without that, you would see three unrelated fragments.

The jobs that ask the database "anything to do?" several times a second are not recorded. They would bury the interesting traces.

## What the demo shows

Gateway alpha starts failing at 45 seconds and recovers at 100.

1. **Before:** alpha gets about 90% of the traffic. The gateways are about equally good, and alpha has priority in a tie.
2. **Alpha gets worse:** its measured success rate falls and beta wins the comparison. After about 30 seconds alpha gets almost nothing.
3. **The circuit breaker never opens.** That surprised us, and we checked it against the database. The breaker needs 20 results in 30 seconds for one method, half of them bad. The router moved the traffic away before that much evidence came together. They do different jobs: the router handles "a bit worse", the breaker handles "broken".
4. **Alpha recovers, but its traffic does not return at once.** Nobody tells the router. The old bad results have to become too old to count. When little evidence is left, the router is unsure about alpha, tries it again, and the good results bring the traffic back.

Point 4 is a trade-off. A shorter memory would bring alpha back sooner, but a few unlucky payments would then also be enough to drop a healthy gateway.

## The dashboard's three safety questions

- **Who has the key?** The admin key can switch gateways off. It stays on the dashboard's server. A browser cannot keep a secret: everyone can read what it downloads.
- **Who can ask?** There is no login, so only this machine can reach the dashboard. But a bad website open in another tab is also "on this machine". It could send `POST localhost:3000/...` for you. So changes are accepted only when the browser says they come from our own page.
- **What can be asked?** The browser asks for "the share chart", not for a database query of its choice.

## How we know the numbers are right

A chart can look convincing and be wrong. After a run, `scripts/compare-truth.py` compares every charge the simulator really made with what Postgres says. The metrics are compared with Postgres too. All three must agree.

One mistake we found only by looking at the screen: the success-rate line jumped between 0% and 100%. The calculation was right, but it was based on one or two payments. A rate from two payments is noise, so the chart now shows a gap.

## Questions to be able to answer

1. Why count after the commit? Which small error remains?
2. Why is a payment id a bad metric label but a good trace attribute?
3. How can the worker add to a trace that started in another program a minute ago?
4. Why did the breaker stay closed while alpha was failing 65% of its payments?
5. Alpha is healthy again. Why does its traffic take a while to come back, and what would you change to speed that up? What would that cost?
6. The dashboard is only reachable from localhost. Why is that not enough?
7. Why must a new scenario wait until all payments of the last one have settled?
8. Why does the strategy live in Postgres and not in Redis or in the configuration file?
