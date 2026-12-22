# Works from Git Bash, PowerShell or Linux with GNU make installed.
ifeq ($(OS),Windows_NT)
GRADLEW := "$(CURDIR)/gradlew.bat"
else
GRADLEW := ./gradlew
endif
# corepack ships with Node, so nobody needs a global pnpm install.
PNPM ?= corepack pnpm

.PHONY: up up-observability down test test-java test-ts fmt logs ps clean bench infra-check cloud-rehearsal up-cloud plan-cloud down-cloud sim-run sim-hash sim-drive chaos invariants

up: ## Build and start the whole local stack; returns when every service is healthy
	docker compose up -d --build --wait

up-observability: export TRACES_EXPORTER = otlp
up-observability: ## Like `up`, plus Prometheus, Tempo and Grafana (http://localhost:3001) and the dashboard (http://localhost:3000)
	docker compose --profile observability up -d --build --wait

down: ## Stop the local stack and delete its data volume
	docker compose --profile observability down -v

logs: ## Follow logs of all services
	docker compose logs -f

ps: ## Show service status
	docker compose ps

test: test-java test-ts ## Lint + type-check + all tests (Java needs Docker for Testcontainers)

test-java:
	$(GRADLEW) check

test-ts:
	$(PNPM) install --frozen-lockfile
	$(PNPM) -r run lint
	$(PNPM) -r run typecheck
	$(PNPM) -r run test

fmt: ## Auto-format Java and TypeScript
	$(GRADLEW) spotlessApply
	$(PNPM) -r exec prettier --write .

SCENARIO ?= degradation
SEED ?= 42

sim-run: ## Run a scenario headless in virtual time and print the full summary (make sim-run SCENARIO=steady SEED=1)
	$(PNPM) --filter simulator run scenario $(SCENARIO) --seed $(SEED)

sim-hash: ## Print only the ground-truth hash. Run it twice: identical runs print identical hashes
	$(PNPM) --filter simulator run scenario $(SCENARIO) --seed $(SEED) --hash-only

sim-drive: ## Run a scenario live against the running stack (make sim-drive SCENARIO=degradation SEED=42)
	$(PNPM) --filter simulator run drive $(SCENARIO) --seed $(SEED)

chaos: ## All seven chaos tests on a throwaway stack, with the invariant checker after each
	bash scripts/chaos-all.sh

invariants: ## Check every invariant of the running stack, also against what the gateways really did
	python scripts/check-invariants.py

clean:
	$(GRADLEW) clean

bench: ## Every number in docs/RESULTS.md, from scratch (about 3 hours; leave the machine alone)
	python bench/load-test.py steps
	python bench/load-test.py hold --rate 100
	python bench/load-test.py overload --rate 250
	python bench/load-test.py costs --rate 80
	python bench/compare-strategies.py
	python bench/report.py

infra-check: ## Format, validate, lint, scan and test the Terraform code; needs no AWS account
	bash scripts/infra-check.sh

# These use your own AWS login and cost money. See docs/DEPLOY.md first.
up-cloud: ## Build and push the images, create the AWS stack and run the smoke test
	bash scripts/cloud.sh up

plan-cloud: ## Show what up-cloud would change
	bash scripts/cloud.sh plan

down-cloud: ## Destroy the AWS stack and everything in it
	bash scripts/cloud.sh down

cloud-rehearsal: ## The cloud setup on this machine: SQS protocol, generated keys, restricted database user, smoke test
	bash scripts/cloud-rehearsal.sh
