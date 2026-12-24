# Demo script: 2 minutes

**Before:** `make up-observability`, open http://localhost:3000/live. Send some traffic first, so that nothing is cold: press **Start the demo** once, let it finish, and start the real one after that.

| Time | Do | Say |
| --- | --- | --- |
| 0:00 | Live console (`/live`). Press **Start the demo** | "A merchant sends one request; this engine picks one of three payment gateways. All three are simulated, so I can break them on purpose and I know what they really did." |
| 0:15 | Point at the traffic split | "It learns from live results. It draws a plausible success rate for each gateway and takes the best, so it keeps trying the others a little. That is Thompson sampling." |
| 0:45 | Alpha starts failing | "Alpha just broke. Nobody told the engine." |
| 0:55 | Alpha's share drops | "Traffic is moving away. The success rate of customers hardly moves, because declined payments get a second chance somewhere else." |
| 1:10 | **Payments**, open one with two attempts | "Here is why this one went where it went: what the engine knew at that moment, and the numbers it drew." |
| 1:25 | Point at an attempt that was `unknown` | "This one got no answer. The easy thing would be to try the next gateway, and that is how people get charged twice. So it waits, asks the gateway, and only fails over once it is certain that no money moved." |
| 1:45 | Back to the overview; alpha recovers at 1:40 | "Alpha is healthy again and gets its traffic back, thanks to those few exploring payments." |
| 1:55 | Terminal: `python scripts/compare-truth.py` | "And the proof: every charge the gateways really made, compared with our books. No customer paid twice." |

## The 30-second version

Open `/checkout`, choose **Charged, but the answer gets lost** and pay. "The gateway took the money and nobody told us. The simple thing is to try the next one, and the customer pays twice. Watch: it asks first, finds the charge, and stops. Below is what the gateways really did; the engine never sees that table."

Then **The gateway says no, then charges anyway**: "Here two charges really happen, and no engine can prevent it. It has to notice and send one back."

## The part that is mine: when is a "no" final?

Start the stack with the learned wait switched on (PowerShell: `$env:FAILOVER_WAIT='learned'` before `make up-observability`).

1. `/checkout`, choose **The gateway says no, then charges anyway** and pay. "Same card as before. This time the engine does not believe the 'no' yet. It has no record of this gateway, so it waits as long as it can and keeps asking. The charge appears, and the customer has paid once. Nothing to send back."
2. `/health`, the panel about trust. "This is each gateway's record: how often it refused, and how often it charged after all. A gateway has to earn a short wait: 598 clean refusals for a limit of 1 in 200."
3. "I measured it: 36 double charges per 1,000 failovers without the wait, 0.5 with it. Always waiting 30 seconds is even safer. Learning is for the gateways that do not deserve that."

## If they ask for more

- **"What if I kill it?"** `make chaos` does that, seven ways.
- **"How fast is it?"** [RESULTS.md](RESULTS.md), with the parts that did not go well.
- **"Show me the hardest bug."** [learn/08](learn/08-hardening.md): the property test that could not find two planted bugs, until its order of events was changed.
