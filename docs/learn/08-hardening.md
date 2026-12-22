# Phase 8 in plain language: trying to break it

## Tests you think of, and tests you do not

A normal test checks one story: "alpha times out, then the status check says charged". You can only write stories you thought of. The bugs that lose money are in the others.

A **property test** turns this around. You write down what must *always* be true and let the computer invent the stories. Ours invents payments, lying gateways, crashes before and after the money moves, webhooks that are late, double or in the wrong order, and workers running at the same moment. Then it asks one question: **did every customer pay exactly what we say they paid?**

If it finds a failure, it shortens the story to the smallest one that still fails.

## The fake gateway remembers two things

What it *did* (took the money or not) and what it *said* (success, failed, nothing at all). Every hard case in payments is a difference between the two:

| It did | It said | Name |
| --- | --- | --- |
| Charged | nothing | Ghost success |
| Not charged | nothing | Lost request |
| Charged later | "failed" | Late success, a possible double charge |

## Who tests the test?

A test that never fails proves nothing. So we put four real bugs into copies of the code and ran the test against them. **Two were not found.** At the end of each story every webhook arrived first and repaired the mistake before anyone looked. We made the workers go first, and then all four bugs were found.

This is called mutation testing. It is the best answer to "how do you know your tests are good?"

## Invariants: what must always be true

1. A payment keeps at most one charge.
2. The ledger balances.
3. Every charge has ledger entries.
4. Refunds never exceed the capture.
5. Nothing stays "unknown" forever: it is solved or a human is asked.

We check them every minute, after every integration test and after every scenario.

But a checker that reads only our own database can be fooled. We made the engine forget one charge *completely*: payment "failed", no ledger entry. Our books were perfectly consistent, and wrong. Only the comparison with the gateway's memory found it. That is why real payment companies reconcile with settlement files every day.

## Pulling the plug

`docker kill` stops a program at once: no goodbye, no cleanup.

- **Killing the API** while 60 charges were on their way. The clients got a connection error and tried again with the same key. The retry did *not* send the charge again. It marked the attempt as unknown, asked the gateway, and captured. 60 payments, 60 charges.
- **Killing the worker** while it publishes events. It first sends an event and then marks it as sent. If it dies in between, it sends the event again after the restart. So some events arrive twice, but none is lost. The other order (mark first, then send) would lose events. Twice is harmless, because each event has an id and the receiver can skip one it knows.

In our first try the API kill hit nothing: the payments were already finished. All checks passed, and the test was worthless. Now it fails if the kill did not interrupt anything.

## Questions to be able to answer

1. What is the difference between an example test and a property test?
2. Your property test passed. How do you know it can find bugs?
3. Why does the engine's own database not prove that the engine is right?
4. The API dies after the gateway charged but before we saved the answer. Walk through what happens next.
5. Why "at least once" and not "exactly once"? What must the consumer do?
6. Why does the checker report violations but never fix them?
7. Why is the metric "not a number" when the check cannot run?
8. A payment has been accepted but the API dies before choosing a gateway. Who finishes it? (Two answers.)
