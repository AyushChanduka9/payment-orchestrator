# Phase 9: Measuring it

The numbers are in [RESULTS.md](../RESULTS.md). This page is about how to measure without fooling yourself, which is harder than it sounds.

## Average, p50, p99

Sort all answers by time. **p50** is the one in the middle, **p99** the one that 99 of 100 answers beat. The average hides the bad ones: if 99 people wait 10 ms and one waits 10 seconds, the average is 110 ms, which nobody experienced. A merchant with thousands of customers has many at p99, every day.

## Five ways to get a nice and wrong number

1. **Measure a cold program.** Java starts slow, watches which code is hot, and compiles that code while it runs. Our CPU use per payment nearly halved in the first three minutes. So: warm up first, then measure.
2. **Let the test client wait.** If the client sends the next request only after the last answer, a slow server gets fewer requests and looks fine. Our client sends 100 per second no matter what. (The mistake is called *coordinated omission*.)
3. **Count somebody else's time.** The gateway takes 50 ms. That is not our speed, so we subtract it.
4. **Compare runs with different luck.** One strategy could simply meet richer customers. Here the seed decides every customer and every bank's answer, so all three strategies play the same cards.
5. **Try once.** A single run can be a lucky run. The important scenario ran with three seeds.

And one more: **forget to check the result.** A payment system that is fast and loses money is not fast. Every run ends with the invariant checks.

## Where the time goes

We expected more payments per second than we got, so we looked, one suspect at a time:

| Suspect | How we checked | Guilty? |
| --- | --- | --- |
| Too few database connections | 10, 20, 30 | No |
| The tracing agent | Switched it off | About a seventh of the API's CPU, but not the limit |
| Too many threads at once | Allowed only 4 | No |
| A cold JVM | Kept going for three minutes | Yes, at the start |
| Many small transactions | Counted them: about 15 per payment | **Yes** |

Each transaction ends with "is it safely on the disk?". That question costs about a millisecond, plus CPU on both sides. Postgres has a switch to stop asking (`synchronous_commit = off`). It would make us much faster, and a power cut could then erase a payment that we have already confirmed. For money the answer is no.

The honest way to go faster is to ask less often: do the same work in fewer transactions.

## The queue that kills you

A server can do 100 per second and 150 arrive. After ten seconds 500 are waiting, and everyone waits 5 seconds. Soon all clients give up, but the server still works on their requests. It is busy with work that nobody wants any more.

So it is kinder to say *no* early: `503, try again in a second`. The ones who get in are served quickly. The refused ones know for certain that nothing happened, and that is worth a lot in payments.

## Questions to be able to answer

1. Why p99 and not the average?
2. What is coordinated omission?
3. Your engine manages fewer payments per second than a simple web service. Why, and what would you do first?
4. Why not switch off waiting for the disk?
5. How can you compare two routing strategies fairly if every payment is random?
6. Why does a service that is too busy do better when it refuses requests?
7. Why is a 503 better for a merchant than a timeout?
8. In which scenario did the smart strategy *not* win, and why? (See RESULTS.md.)
9. How quickly can the engine possibly notice a broken gateway? What limits it?
