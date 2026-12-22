#!/usr/bin/env bash
# The AWS stack from the command line: the same steps as .github/workflows/deploy.yml.
#   scripts/cloud.sh push|plan|up|smoke|down
# Needs Docker, git, an AWS login (`aws sts get-caller-identity` must work) and
# infra/terraform/stack/terraform.tfvars (copy terraform.tfvars.example). Terraform itself runs from
# its Docker image unless it is installed.
set -euo pipefail
cd "$(dirname "$0")/.."
export MSYS_NO_PATHCONV=1 # Git Bash on Windows must not rewrite container paths
export AWS_REGION="${AWS_REGION:-ap-south-1}"
TF_VERSION=1.17.3
STACK=infra/terraform/stack
# Prints a path the way Docker and Python want it (C:/... on Windows).
here() { pwd -W 2>/dev/null || pwd; }

tf() {
  if command -v terraform >/dev/null; then
    terraform -chdir="$STACK" "$@"
  else
    local home; home=$(cd ~ && here)
    docker run --rm -i $([ -t 0 ] && echo -t) -v "$(here):/repo" -v "$home/.aws:/root/.aws:ro" -w "/repo/$STACK" \
      -e AWS_PROFILE -e AWS_REGION -e AWS_ACCESS_KEY_ID -e AWS_SECRET_ACCESS_KEY -e AWS_SESSION_TOKEN \
      -e TF_VAR_registry -e TF_VAR_image_tag -e TF_VAR_allowed_cidrs -e TF_VAR_alert_email -e TF_VAR_domain_name -e TF_VAR_zone_name \
      "hashicorp/terraform:$TF_VERSION" "$@"
  fi
}

account=$(aws sts get-caller-identity --query Account --output text)
export TF_VAR_registry="$account.dkr.ecr.$AWS_REGION.amazonaws.com"
export TF_VAR_image_tag="${IMAGE_TAG:-$(git rev-parse HEAD)}"

init() { tf init -input=false -backend-config="bucket=payorch-terraform-state-$account" -backend-config="region=$AWS_REGION" >/dev/null; }

push() {
  [ -z "$(git status --porcelain)" ] || { echo "commit first: an image is named after the commit it contains" >&2; exit 1; }
  aws ecr get-login-password | docker login --username AWS --password-stdin "$TF_VAR_registry"
  local name file extra
  while read -r name file extra; do
    local image="$TF_VAR_registry/payorch/$name:$TF_VAR_image_tag"
    if aws ecr describe-images --repository-name "payorch/$name" --image-ids "imageTag=$TF_VAR_image_tag" >/dev/null 2>&1; then
      echo "$name is already there"
      continue
    fi
    # shellcheck disable=SC2086 # extra is deliberately split into words
    docker build --platform linux/amd64 --provenance=false -t "$image" -f "$file" $extra .
    docker push "$image"
  done <<'IMAGES'
payments-api services/Dockerfile --build-arg SERVICE=payments-api
payments-worker services/Dockerfile --build-arg SERVICE=payments-worker
simulator simulator/Dockerfile
dashboard dashboard/Dockerfile
migrate infra/images/migrate/Dockerfile
prometheus infra/images/prometheus/Dockerfile
IMAGES
}

# A copy of the simulator's task, inside the network, that pays 20 times and checks the invariants.
smoke() {
  local out run task code
  out=$(tf output -json smoke)
  run=$(python3 -c '
import json, sys
o = json.load(sys.stdin)
print(json.dumps({
    "cluster": o["cluster"], "taskDefinition": o["task_definition"], "launchType": "FARGATE",
    "networkConfiguration": {"awsvpcConfiguration": {"subnets": o["subnets"], "securityGroups": [o["security_group"]], "assignPublicIp": "ENABLED"}},
    "overrides": {"containerOverrides": [{"name": "simulator", "command": ["node", "dist/smoke.js"],
        "environment": [{"name": "API", "value": o["api"]}, {"name": "WORKER", "value": o["worker"]}]}]}}))' <<<"$out")
  cluster=$(python3 -c 'import json,sys; print(json.load(sys.stdin)["cluster"])' <<<"$out")
  log=$(python3 -c 'import json,sys; print(json.load(sys.stdin)["log_group"])' <<<"$out")
  task=$(aws ecs run-task --cli-input-json "$run" --query 'tasks[0].taskArn' --output text)
  echo "smoke test runs as $task"
  aws ecs wait tasks-stopped --cluster "$cluster" --tasks "$task"
  aws logs get-log-events --log-group-name "$log" --log-stream-name "simulator/simulator/${task##*/}" --query 'events[].message' --output text || true
  code=$(aws ecs describe-tasks --cluster "$cluster" --tasks "$task" --query 'tasks[0].containers[0].exitCode' --output text)
  [ "$code" = 0 ] || { echo "smoke test failed (exit code $code)" >&2; exit 1; }
}

case "${1:-}" in
  push) push ;;
  plan) init; tf plan -input=false ;;
  up)
    push
    init
    tf apply # shows the plan and asks before it creates anything
    smoke
    tf output url
    ;;
  smoke) init; smoke ;;
  down)
    init
    tf destroy # shows what goes and asks
    ;;
  *) sed -n '2,7p' "$0"; exit 2 ;;
esac
