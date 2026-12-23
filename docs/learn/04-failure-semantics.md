# Phase 4 in plain language: what happens when things go wrong

## The one rule

**A timeout is not a failure.** If we ask a gateway to charge a card and hear nothing back, the card may or may not have been charged. If we assume "failed" and try another gateway, we can charge the customer twice. So the engine only moves to another gateway when it has *proof* the first one did not charge.

## What counts as proof

| What we saw | Meaning | Action |
| --- | --- | --- |
| Gateway says declined (insufficient funds, bad card) | The customer was not charged, and another gateway would decline too | Stop. Tell the merchant it failed. |
| Gateway says "try elsewhere" (rate limit, soft error) | Not charged, as far as it knows ([learn/12](12-trust.md)) | Fail over to the next gateway, at once or after a wait |
| Timeout, connection reset, 5xx | **Unknown** | Do not fail over. Ask the gateway what happened. |
| Status API says `succeeded` | Charged | Capture. No failover. |
| Status API says `not_found` (explicitly, and the attempt is 5 s old) | Never charged | Now we may fail over |
| Status API is down, or says `pending` | Still unknown | Wait and ask again later |
| 60 s pass and we still do not know | We cannot decide | Park as `needs_review` for a human. Never fail over. |

The 5 s age matters: a charge that is still in flight may not be visible yet, so an early "not found" is not proof.

## Who does the asking

The API answers the merchant within about 10 s. If the outcome is still unknown, it answers `202 resolving` and a **worker** keeps asking in the background, with growing, randomised pauses between questions (exponential backoff with full jitter, so many workers do not all hit a recovering gateway at the same instant). The gateway's webhook may also arrive first; whichever comes first wins, and the second is a harmless duplicate.

## When a payment is left half-done

If a process dies mid-payment, a **sweeper** in the worker finds payments that have stopped moving. If one was waiting on a gateway call when the process died, it is parked as unknown and resolved by asking the gateway. It is never re-sent: re-sending is how double charges happen.

## The late surprise

Sometimes a gateway reports success *after* we already moved on. We keep the first outcome, because the merchant already heard it, and **reverse the late charge**: first a void (cheap, only possible before settlement), then a refund if the void window has closed. Each reversal has its own id used as the gateway's idempotency key, so a retry after a timeout cannot reverse twice. If a reversal keeps failing, it is flagged loudly for a human, because the customer's money is still taken.

## Circuit breakers

If a gateway starts failing a lot, a breaker opens and traffic goes elsewhere. After a cooldown a small share of traffic probes it, and three successes in a row close it again. The state lives in Redis so every service instance agrees. **If Redis is down the breaker says "closed"**: it is only a hint about which gateway to prefer, and must never stop a payment.

## What was tested, and how

- Pure logic (the status judgement, backoff, routing, breaker) with ordinary tests and randomised property tests.
- The database rules, with a real Postgres: one reversal per late charge, ten concurrent late reports schedule exactly one reversal, four workers check twelve attempts exactly once each.
- Everything end to end in Docker against the simulator (`scripts/e2e-phase4.sh`): a ghost success is found by the resolver with no failover; a lost request is failed over only after the gateway confirms it was never charged; every webhook duplicated and reordered still gives one capture per payment; a real void is executed. In each case the simulator's own record shows exactly one real charge.

## Questions to be able to answer

1. Why can a 404 from the status API not be trusted immediately?
2. Why does the sweeper never re-send a payment that was waiting on a gateway?
3. Why does the breaker fail open when Redis is down?
4. Why keep the first capture instead of refunding it and keeping the late one?
5. Why does a reversal need its own idempotency key?
