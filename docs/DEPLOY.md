# Deploying to AWS

**Status: prepared and checked without an account, not yet run.** `make infra-check` formats, validates, lints, scans and tests the Terraform code against a mocked AWS. A mock accepts things the real AWS may refuse, so expect to fix something on the first real run.

You need: an AWS account, the AWS CLI logged in as an administrator, Docker, Python 3 and Git Bash or Linux.

## Cost: read this first

The stack costs money for every hour it exists, used or not: about 7 small Fargate tasks, a load balancer, a database, a Redis node and public IPv4 addresses. Work out today's price for your region with the [AWS calculator](https://calculator.aws/) before you start. Create it, show it, destroy it the same day.

The budget from step 1 sends an e-mail at 50% and 100% of a monthly limit. It is a warning, not a limit: AWS updates the numbers only a few times a day and stops nothing.

## 1. Once: what stays

```
cd infra/terraform/bootstrap
terraform init
terraform apply -var alert_email=you@example.com -var github_repository=OWNER/REPO
```

This creates the bucket for Terraform's state, the image registry, the budget, and three roles for GitHub. Keep the `terraform.tfstate` file it leaves in that folder (git ignores it). Without GitHub, leave `github_repository` out.

## 2. Create, show, destroy

```
cp infra/terraform/stack/terraform.tfvars.example infra/terraform/stack/terraform.tfvars   # fill it in
make up-cloud
make down-cloud
```

`up-cloud` builds and pushes the images of the current commit, shows the plan and asks, creates everything (the database alone takes several minutes), and runs a smoke test: 20 payments and the invariant checker, from inside the network. AWS sends a confirmation link for the alarms to your address; without a click there are no alarm mails.

Open the printed address. Without your own domain the browser warns about the self-signed certificate; that is expected. User name: anything. Password:

```
aws secretsmanager get-secret-value --secret-id "$(terraform -chdir=infra/terraform/stack output -raw secret_id)" --query SecretString --output text
```

Then press **Start the demo**.

**After `down-cloud`, look at the AWS console once** (ECS, RDS, ElastiCache, load balancers, and the bill the next day). What stays on purpose is the bucket, the images and the budget.

## 3. From GitHub

Repository settings:

1. *Environments*: create `production` and add yourself as required reviewer. **Without the reviewer, every merge deploys without asking.** Limit it to the `main` branch.
2. *Variables*: `AWS_REGION`, `AWS_REGISTRY`, `AWS_STATE_BUCKET`, `AWS_PLAN_ROLE`, `AWS_IMAGES_ROLE`, `AWS_DEPLOY_ROLE` (from the outputs of step 1), `ALERT_EMAIL`, `ALLOWED_CIDRS` as a JSON list such as `["203.0.113.7/32"]`.

No secret is stored in GitHub. From then on: a pull request shows a plan, a merge to main builds images, waits for your approval and deploys. *Actions, Deploy, Run workflow, destroy* removes the stack.

## If something goes wrong

| What you see | Where to look |
| --- | --- |
| Apply waits long for a service, then fails | The new tasks do not become healthy. CloudWatch, log group `/payorch/<service>`; the stream `migrate/...` shows the database migration |
| "real secrets are required" in the log | A key was not passed to the task; the message names it |
| The page does not load at all | Your address has changed: update `allowed_cidrs` |
| 403 "does not answer under that name" | You opened it under another name than the printed one |

## A new version and the database

Old and new tasks run side by side for a minute during a deploy, and the migration runs first. So a migration must not break the version before it: add a column in one release, stop using the old one, and remove it in the next.
