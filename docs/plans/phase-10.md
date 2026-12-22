# Phase 10 plan: cloud and final docs

Approved in advance by the owner. **Exit (from the spec):** deploy from scratch, run a scenario in the cloud, tear down.
The deploy itself needs the owner's AWS account and costs money, so it is prepared and checked here as far as possible without one, and then done together with the owner.

## 1. Finish what the spec promises: merchant webhooks
The spec lists "merchant webhooks: signed, retried, dead-letter queue". So far outbox events reach a queue that nobody reads.
- `Queue` gets `receive` and `ack`; Redis Streams (consumer group) locally, SQS in the cloud, same contract test for both (ElasticMQ stands in for SQS).
- The consumer stores one delivery row per event (duplicates vanish on the primary key), then acks. A sender job posts it, signed with a timestamp, with exponential backoff; after the last try it is `dead` and visible.

## 2. Ready for the internet
- The services connect as `payorch_app`, which can add ledger rows but never change or delete them, and owns nothing. Used locally too, so every test run exercises it.
- No published dev keys: Terraform generates admin key, merchant key, gateway and webhook secrets into Secrets Manager. The services refuse to start with a dev default when `PAYORCH_REQUIRE_REAL_SECRETS` is set.
- Dashboard: password, and an allowed host name; the network also limits who can reach it.

## 3. Terraform (`infra/terraform/`)
Network, data (RDS, ElastiCache), queues, secrets, ECR, one reusable ECS service module, load balancer, alarms and budget, GitHub's role (OIDC, no stored AWS keys).
Checked by `fmt`, `validate`, tflint, a security scan and `terraform test` with a mocked AWS (no account needed).

## 4. Pipeline
Pull request: tests and `terraform plan`. Main: build and push images, manual approval, apply, migrate as a one-off task, rolling update with automatic rollback, smoke test.
`make up-cloud`, `make down-cloud`.

## 5. Docs
Final README, `ARCHITECTURE.md`, demo script, `docs/learn/09` and `10`, deploy guide with costs.
