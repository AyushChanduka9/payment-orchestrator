# Phase 3: the core flow (one gateway)

## What exists now

A merchant can `POST /v1/payments` with an `Idempotency-Key`. The engine records the payment, picks the only gateway (alpha), calls it, and answers with the payment's state. The gateway can also report afterwards by webhook. Everything is stored in Postgres, and every state change writes an outbox event that a worker copies to a queue.

## The one idea to hold on to

**A timeout is not a failure.** If the gateway call times out, we do not know whether the customer was charged. So the attempt becomes `unknown` and the payment `resolving`. Nothing else happens: no retry, no second gateway. Phase 4 builds the resolver that finds the truth. In Phase 3 the only thing that resolves it is a webhook.

## How one request flows

1. **Claim.** One short transaction creates the payment (`created`), claims the idempotency key (`in_progress`) and writes a `payment.created` outbox event. Then the transaction ends.
2. **Work with no transaction open.** `created -> routing`; the router picks a gateway; we insert the attempt as `pending` and move the payment to `attempt_pending`; we call the gateway. We never hold a database transaction while waiting on the network, because a slow gateway would pin connections and locks.
3. **Apply the outcome** in one more short transaction (below).
4. **Store the response** on the key so a retry gets the same answer.

## The state-change gate

Two things can tell us how an attempt ended: the HTTP response and the webhook. Both call `applyAttemptOutcome`. It locks the payment row, re-reads the attempt, asks a pure function what the outcome means given the current states, and then either applies it, ignores it as a duplicate, or flags a contradiction.

- Success arrives twice (HTTP and webhook): the second is a no-op.
- The call times out, but the webhook already captured the payment: the late "unknown" is stale, so it is ignored.
- A webhook says "success" for an attempt we recorded as declined: nothing changes, and we log it loudly. (Phase 4 handles the real double-charge case.)

The `UPDATE ... WHERE state = ? AND version = ?` is a second safety net: if some bug skipped the lock, the update would match zero rows and we would roll back instead of guessing.

## Idempotency, and what a crash does

- Same key and body: replay the stored response. Different body: 422. Same key while the first is still running: 409.
- The key has a 30-second **lease**. If the process dies mid-request, the key stays `in_progress`. After the lease runs out a retry takes it over and continues the *same* payment. If the dead request was mid-attempt, the payment goes to `resolving` and the gateway is not called again.
- 20 identical requests at once produce one payment and one gateway call (tested).

## Webhooks

1. Check the HMAC signature on the raw bytes first. A forged event gets 401 and is never stored. If we stored it, a forger could use up a real event's id and make the real delivery look like a duplicate.
2. Insert the event with `ON CONFLICT DO NOTHING`. A conflict means we have seen it: acknowledge and stop.
3. Apply it through the same gate as the HTTP response.

If anything fails, the transaction rolls back, the event row too, and the gateway's retry gets a fresh chance.

## The outbox

"Change the state, then publish an event" can crash in the middle and lose the event. Instead, the event is a row written in the same transaction as the state change. The worker publishes committed rows to the queue and marks them done. A crash between publish and mark means the row is sent again, so delivery is **at least once** and consumers dedupe on the event id.

## What I ran, for real

- `./gradlew check` passes (unit tests, jqwik properties, WireMock adapter tests, and the Testcontainers integration tests, including the adapter against the real simulator container).
- In compose, with the simulator set so the charge succeeds but the response is lost: the API returned `202 resolving` after the 3-second read timeout, and about 5 seconds later the simulator's webhook moved the payment to `captured`. The simulator's ground truth showed one charge per payment. The outbox had 5 events, all published to the Redis stream.

## What could go wrong / not done yet

- Nothing resolves a `resolving` payment except a webhook. A dropped webhook leaves it stuck until Phase 4.
- A crash right after claiming the key, before routing, is handled by the same resume loop but has no test that forces it.
- No failover and no 10-second budget yet (one gateway, fixed 3-second read timeout).
- Outbox events can reach the queue out of order when several publishers run.
- GitHub Actions has never run; nothing is pushed.
