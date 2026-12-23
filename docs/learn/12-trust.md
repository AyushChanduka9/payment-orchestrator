# Phase 12: when is a "no" final?

So far the engine had one golden rule: only try another gateway once the first one says "not charged". This phase asks the next question. **What if "not charged" is true now, and wrong in eight seconds?**

It happens. The bank answers the gateway late, the gateway has already told us "failed", and then the money moves after all. If we went to a second gateway in the meantime, the customer has paid twice. We send one charge back, but for days the money is missing.

## The idea

Some gateways keep their word, some do not. So do not treat them all alike: **remember what each gateway did after its earlier refusals**, and wait only as long as its record requires.

Think of a friend who says "I'm not coming tonight". One friend always means it. Another turns up an hour later half of the time. You would give away the first friend's seat at once, and keep the second friend's seat for a while.

## What happens after a "no"

1. The engine looks up this gateway's record and picks a wait: 0, 2, 5, 10, 20 or 30 seconds.
2. During the wait it keeps asking. If the charge appears, the payment is finished: one gateway, one charge.
3. After the wait it asks **once more**. Only a fresh "no" lets the payment move on.
4. Even then it keeps asking for ten minutes. A charge that appears now is sent back. And the record gets one more entry, good or bad.

## Why not just the average?

A gateway has refused 20 payments and never charged one later. Is it safe?

Throw a coin with a 5% chance of "charged after all" 20 times: in about one of three tries you see nothing. So "0 of 20" proves little. The engine asks a stricter question: **what is the worst rate that would still fit what I saw?** For 0 of 20 that is 14%. For 0 of 598 it is just under 0.5%, which is 1 in 200, our limit.

| Refusals seen | Charged later | Worst rate that still fits | Good enough? |
| --- | --- | --- | --- |
| 20 | 0 | 14% | no |
| 100 | 0 | 3% | no |
| 598 | 0 | 0.5% | yes, just |
| 598 | 1 | 0.8% | no |

That is why a new gateway starts with the longest wait. It has to earn a shorter one.

## Three details that matter

- **Bad news counts at once, good news only after the last question.** Otherwise a gateway looks honest simply because we have not waited long enough to catch it.
- **Another "no" does not shorten the wait.** The gateway repeating itself is not new information. What counts is time without a charge.
- **People change, and so do gateways.** If one suddenly breaks its word far more often than before, its old good record is thrown away.

## The bug that only real traffic showed

All tests were green. In the first trial with real traffic, a wait of 5 seconds took 23.

The worker asked its questions in rounds, and the next round started when the last one was finished. One of the questions sometimes led to a failover, which includes a whole charge at another gateway and takes seconds. Everybody else stood in line behind it. Tests with one payment at a time cannot show a queue.

Now rounds overlap. It is safe because each question is first claimed in the database, so two rounds can never ask the same one. That was already true, because two workers had to be possible from the beginning.

## What could go wrong

- **A gateway starts misbehaving today.** The first cases slip through. The record is about the past.
- **The charge comes after ten minutes and nobody tells us.** Then only the daily settlement file shows it.
- **We look at the record again and again.** Each look is a new chance to be fooled by luck. In a simulation of a gateway slightly worse than the limit, looking 100 times fooled us in about 19% of the cases, not 5%.
- **Customers leave while they wait.** We measure the wait, not how many leave.
- **The rates are invented.** Our simulated gateways change their mind as often as we tell them to. How often real ones do it, this project cannot say.

## Questions to be able to answer

1. Why is it not enough to wait 30 seconds for every gateway?
2. Why does "0 of 20" not mean 0%? What does the engine use instead?
3. Why does a webhook saying "failed" after the wait not allow the failover?
4. Why did this need no new payment state?
5. Why is a clean refusal counted late, but a broken promise at once?
6. Hyperswitch and Razorpay exist. What does this do that you did not find there, and what does it not prove?
7. What happens if the learned wait turns out to be wrong?
