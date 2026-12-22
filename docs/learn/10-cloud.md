# Phase 10: Into the cloud

## Infrastructure as code

You could click the network, the database and the services together in the AWS console. Next month nobody would know what was clicked. **Terraform** describes the wanted state in files. It compares them with what exists and shows the difference (the *plan*) before it changes anything. The same files create everything and delete everything.

It has to remember what it created. That memory is the **state** file. It lies in a bucket, and a lock stops two people from changing things at once. Everything in the state is readable, so our passwords are deliberately not in it.

## What runs where

| Local | AWS | Why |
| --- | --- | --- |
| docker compose | ECS on Fargate | Runs our containers without servers to look after |
| Postgres container | RDS | Backups, updates and a standby copy are a setting |
| Redis container | ElastiCache | Same idea |
| Redis Streams | SQS | A queue without a server; built-in dead-letter queue |
| `.env`-style defaults | Secrets Manager | Keys are generated and never seen by a person |

The code hardly notices. `Queue` has two implementations, and one test checks that both keep the same promises. That is what an interface is for.

## Who may talk to whom

Think of a building. The **load balancer** is the only front door. A **security group** is a guard at each room who knows from which rooms people may come. The database's guard accepts only people from the services' room.

**Least privilege** means everyone gets only the keys they need:

- The services' database user can add to the ledger but never change it.
- The running code of the simulator has no AWS permissions at all.
- A pull request can look at AWS but not touch it.

If one part is broken into, the damage stays small.

## How a change reaches AWS

1. Pull request: all tests, and a plan of what would change.
2. Merge: images are built. Each is named after its commit, so we always know what is running.
3. **A person approves.**
4. New tasks start next to the old ones. First a small container updates the database. When the new tasks are healthy, the old ones stop. If they never get healthy, AWS goes back to the old version by itself.
5. A smoke test pays 20 times and checks the books.

GitHub stores no AWS password. It shows AWS a signed note ("I am the approved deploy job of this repository"), and AWS checks the signature. A key that does not exist cannot leak.

## Telling the merchant

When a payment changes, the merchant's server gets a message. Three problems, three answers:

| Problem | Answer |
| --- | --- |
| Is it really from us? | A signature that only we and the merchant can compute |
| Could someone record it and send it again later? | The time is part of the signature; the merchant refuses old ones |
| Their server is down | Try again after 5 seconds, then 10, 20 ... up to an hour, 15 times. Then a person looks |

The merchant may get the same message twice, so each has an id. It is the same rule as everywhere in this project: *at least once, plus an id*.

## The alarm that rings when it is quiet

An alarm "more than 0 violations" has a hole: if the checker crashes, there are no violations either. So the checker reports a zero every minute, and the alarm also rings when no report comes.

## Questions to be able to answer

1. What is in Terraform's state, and why is it sensitive?
2. Your services have public IP addresses. Is that safe? What would you do with real money?
3. How does GitHub get into AWS without a stored key?
4. Why must a database migration not break the previous version of the code?
5. A webhook has a correct signature. Why should the merchant still look at the time?
6. Why does the consumer store the event before it acknowledges it, and not the other way round?
7. What happens to a message that can never be processed?
8. Which parts of this setup would you change first for production?
9. Why can the services not simply use the database owner's account?
