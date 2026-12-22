#!/usr/bin/env bash
# Everything that can be checked about infra/terraform without an AWS account. Tools run from their
# Docker images, so nothing has to be installed.
set -euo pipefail
cd "$(dirname "$0")/.."
export MSYS_NO_PATHCONV=1
dir=$(pwd -W 2>/dev/null || pwd)
tool() { docker run --rm -v "$dir/infra/terraform:/tf" -v payorch-tf-cache:/cache -e TF_PLUGIN_CACHE_DIR=/cache -e AWS_REGION=ap-south-1 -w "/tf/$1" "${@:2}"; }

echo "== format";   tool . hashicorp/terraform:1.17.3 fmt -check -recursive -diff
for part in bootstrap stack modules/service; do
  echo "== $part: validate"
  tool $part hashicorp/terraform:1.17.3 init -backend=false -input=false >/dev/null
  tool $part hashicorp/terraform:1.17.3 validate
  echo "== $part: tests (AWS is mocked)"
  tool $part hashicorp/terraform:1.17.3 test
done
# GITHUB_TOKEN, if set, avoids the low download limit for anonymous users that CI machines share.
echo "== lint";     tool . -e GITHUB_TOKEN --entrypoint sh ghcr.io/terraform-linters/tflint:v0.66.0 -c "tflint --init >/dev/null && tflint --recursive --config=/tf/.tflint.hcl"
echo "== security"; tool . aquasec/trivy:0.77.0 config --quiet --exit-code 1 --severity HIGH,CRITICAL --ignorefile /tf/.trivyignore --skip-dirs '**/.terraform' .
echo "all infrastructure checks passed"
