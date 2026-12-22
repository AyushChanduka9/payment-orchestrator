# Phase 6 in plain language: the ledger, refunds and reconciliation

## Why keep books at all?

The payments table says *what state* a payment is in. It does not say *where the money is*. "How much does alpha owe us?" or "how much do we owe this merchant?" would need a clever query over several tables, and a bug in that query would look like money.

Double-entry bookkeeping solves this with one rule: **money never appears or vanishes, it only moves from one account to another.** Every event is written twice, once where the money leaves (credit) and once where it arrives (debit). If the two sides differ, something is wrong, and you know at once.

## A payment of ₹1,000 with a ₹20 fee

1. The customer pays: alpha holds ₹1,000 for us, and we owe the merchant ₹1,000.
2. Alpha keeps ₹20: it now owes us ₹980.
3. The merchant bears that fee: we owe them ₹980.

**A refund** has two moments. When it is requested, the merchant gives up the money. When the gateway confirms it, the customer has it. In between it sits in its own account, `refunds_payable`, so it is always clear how much is on its way.

**A double charge** is different: that money was never the merchant's. It goes straight to "owed back to customers" and leaves again when the charge is reversed. The fee on it is our loss.

## Three rules the database enforces

- A set of lines must balance, or the whole transaction fails.
- Lines are never changed or deleted. A mistake is corrected by a new entry, so history stays visible.
- The same event cannot be booked twice.

Why not check this in Java? Because the Java code is what we are protecting ourselves from.

The booking also happens in the *same transaction* as the state change. A crash leaves both or neither.

## Refunding without giving back too much

Two people click "refund ₹600" on a ₹1,000 payment at the same moment. If the code first reads "₹0 refunded so far" and then writes, both pass. Instead, one SQL statement checks and reserves together. The database makes the second one wait, and it then sees that only ₹400 is left.

Then the worker calls the gateway, with the refund's own id as the key, so a retry can never refund twice. Three answers are possible:

- **Yes:** done.
- **No:** nothing moved, so the merchant gets the money back.
- **Silence:** we keep trying. If we never find out, the money *stays reserved* and a person looks at it. Silence is not a no. It is the same rule as in Phase 4.

## Reconciliation: do both sides tell the same story?

Every gateway sends a daily file with what it did. We compare it with our records in both directions:

| Difference | Example |
| --- | --- |
| Missing in the engine | The gateway charged someone and we think it failed |
| Missing at the gateway | We say captured, the gateway has never heard of it |
| Amount or fee mismatch | ₹1,000 here, ₹1,001 there |
| Status mismatch | Both know it, but disagree on whether it happened |

Two traps:

- **Very recent payments** may simply not have reached us yet. Those are left for the next run.
- **Midnight.** A charge at 23:59:59 that we hear about at 00:00:03 is in yesterday's file but in today's records. We look in both files before complaining.

The job only reports. If it repaired things itself, it might "correct" our books to match a wrong file, and nobody would learn about the bug.

## How we know it works

After each of the six scenarios, a script checks that the books balance, that each gateway owes exactly what the simulator's hidden truth says, and that honest files show no difference. Then it makes the files lie in known ways and checks that exactly those lies are found, no more and no fewer. A check that never fails proves nothing, so we make it fail on purpose.

## Questions to be able to answer

1. Why does the balance check run at commit and not on each line?
2. Why reserve the refund before calling the gateway and not after?
3. What happens to the money if a refund times out eight times? Why?
4. Why does a double charge not go through the merchant's account?
5. Why fetch the gateway's file before reading our own records?
6. If the ledger balances, are the books necessarily right? (No. What else do we compare?)
