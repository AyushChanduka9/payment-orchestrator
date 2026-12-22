# Phase 5 in plain language: choosing the gateway

## The problem

A fixed list ("always try alpha first") works until alpha has a bad day. The engine should notice, send payments elsewhere, and come back once alpha is well again. It should also be able to say why it chose what it chose.

## Two steps

1. **Who is allowed?** Leave out gateways that do not support the payment, are disabled, were already tried for this payment, or have an open circuit breaker.
2. **Who is best?** Score the rest with the active strategy:
   - **Static:** the fixed list. The baseline to compare with.
   - **Success rate** (default): the best recent success rate.
   - **Cost aware:** expected value, `p x (amount - fee) - (1 - p) x cost of a failure`. On a small payment a cheap gateway can beat a slightly more reliable one.

## What counts as a success rate

- Results are kept per **gateway, method and bank** (or card network), because one bank's outage should not make a gateway look bad for everyone. With fewer than 20 results for the bank, we use the gateway-and-method figure.
- Only the last **60 seconds** (or 500 results) count.
- **Hard declines are left out.** "Insufficient funds" says something about the customer, not the gateway. Errors, timeouts and rate limits do count.
- With no evidence, a gateway is assumed to be 98% good, worth 20 results. Real results soon outweigh that.

## Ties

97% against 98% over a hundred payments is mostly luck. If we chased every small difference, traffic would bounce around for nothing. So gateways within 3 points count as tied and the fixed list decides. The price: a gateway that really is 2 points worse can keep its traffic.

## Thompson sampling: how a gateway earns its way back

If alpha gets no payments, we never learn that it has recovered. So we explore a little:

- For each gateway, picture the range of success rates that would fit what we have seen. Few results give a wide range, many give a narrow one. (This is a Beta distribution.)
- Draw one random value from each range and see who wins.
- If that is not the usual favourite, send this payment there as a test, for at most 5% of payments.

A gateway we know little about has a wide range, so it wins a draw now and then. A gateway we *know* is bad almost never does. That is better than testing at random, which would keep wasting payments on gateways we already know are broken.

A failover attempt never explores. That customer has already met one failure.

## How this differs from the circuit breaker

The breaker is an emergency switch: half of recent calls failing turns the gateway off. In our degradation scenario about a third of alpha's calls fail for gateway reasons, so the breaker stays closed. Routing handles this middle ground, where a gateway is poor but not dead.

When a breaker does open, it later lets a few test payments through. Such a test must go to that gateway even though its score is terrible, or it would never be tested and never return.

## When Redis is down

The numbers live in Redis so that every server sees the same ones. If Redis does not answer within 50 ms, routing uses the fixed list, records that in the decision, and does not ask Redis again for 2 seconds. Payments go on. Money state is never in Redis.

## Explaining a decision

`GET /v1/payments/{id}/decision` lists, for each attempt, every candidate with its counts, success rate, random draw, fee and score, why any were left out, and one sentence on why the winner won. The row is written in the same transaction as the attempt, so no attempt lacks an explanation.

## What could go wrong

- **Few payments, slow learning.** With one payment a minute, 60 seconds of history is nearly empty and routing is close to the fixed list.
- **The 5% cap is per server.** Each server counts for itself, so the total is only roughly 5%.
- **The bank list is fixed in code.** Unknown banks share one bucket, on purpose: the bank name comes from the merchant, and trusting it would let anyone fill Redis with new keys.
- **The ₹5 failure cost is a guess.** Changing it changes which payments go to the cheap gateway.

## Questions to be able to answer

1. Why leave hard declines out of the success rate?
2. Why is a longer window not simply better?
3. Why Thompson sampling instead of sending a random 5% somewhere?
4. Why does the breaker not open in the degradation scenario?
5. Why must a half-open probe ignore the score?
6. What happens to a payment if Redis hangs in the middle of routing?
