#!/usr/bin/env bash
# All seven chaos tests on a throwaway stack (project "chaos", its own ports and volumes), each
# followed by the invariant checker. Usage: scripts/chaos-all.sh   (KEEP=1 leaves the stack running)
#   tests 3 4 5 7: e2e-phase4.sh    test 6: chaos-redis-restart.sh    tests 1 2: chaos-kill.py
set -u
cd "$(dirname "$0")/.."
export COMPOSE_PROJECT_NAME=chaos API_PORT=18080 WORKER_PORT=18081 SIM_PORT=14000 POSTGRES_PORT=15432 REDIS_PORT=16379
export API=http://127.0.0.1:$API_PORT SIM=http://127.0.0.1:$SIM_PORT WORKER=http://127.0.0.1:$WORKER_PORT
[ -n "${KEEP:-}" ] || trap 'docker compose down -v >/dev/null 2>&1' EXIT
rc=0
step() { echo; echo "######## $1"; shift; "$@" || { rc=1; echo "######## FAILED"; }; }

# Static routing first: these tests need to know which gateway is tried first.
ROUTING_STRATEGY=static docker compose up -d --build --wait >/dev/null 2>&1 || { echo "the stack did not start"; exit 1; }
step "3, 4, 5, 7: ghost success, late success, webhooks, same key twice" bash scripts/e2e-phase4.sh
step "invariants" python scripts/check-invariants.py
docker compose up -d --wait >/dev/null 2>&1 # back to the default strategy
step "6: Redis restart" bash scripts/chaos-redis-restart.sh
step "invariants" python scripts/check-invariants.py
step "1, 2: kill the API and the worker" python scripts/chaos-kill.py
echo; echo "chaos: $([ $rc = 0 ] && echo ALL PASSED || echo FAILED)"; exit $rc
