#!/usr/bin/env bash
# Phase 6 exit check: runs all six scenarios live, with refunds, and verifies the books after each.
# Uses three throwaway stacks side by side (projects ledger1..3, own ports and volumes, removed at
# the end), so it takes about 20 minutes instead of 50. This checks correctness, not speed.
set -u
cd "$(dirname "$0")/.."
OUT=${OUT:-bench/results/phase6-ledger}
SEED=${SEED:-42}
mkdir -p "$OUT"
docker compose build -q || exit 1

lane() { # lane N SCENARIO...
  local n=$1 rc=0; shift
  export API_PORT=$((18080 + n)) WORKER_PORT=$((18180 + n)) SIM_PORT=$((14000 + n))
  export POSTGRES_PORT=$((15432 + n)) REDIS_PORT=$((16379 + n))
  export API=http://localhost:$API_PORT WORKER=http://localhost:$WORKER_PORT SIM=http://localhost:$SIM_PORT
  for s in "$@"; do
    docker compose -p "ledger$n" up -d --wait >/dev/null 2>&1 || { echo "$s: stack did not start"; rc=1; break; }
    { echo "== $s (seed $SEED)"
      (cd simulator && corepack pnpm run drive "$s" --seed "$SEED" --out "../$OUT/$s.json") || echo "  FAIL the driver reported errors"
      python scripts/verify-books.py "ledger$n"
    } > "$OUT/$s.log" 2>&1
    grep -q "^  FAIL" "$OUT/$s.log" && rc=1
    grep -q "^failures: 0" "$OUT/$s.log" || rc=1
    docker compose -p "ledger$n" down -v >/dev/null 2>&1
  done
  return $rc
}
lane 1 degradation steady & a=$!
lane 2 flapping cost-tradeoff & b=$!
lane 3 bank-outage ghost-storm & c=$!
rc=0; for p in $a $b $c; do wait $p || rc=1; done
grep -hE "^==|PASS|FAIL|^       |counts:|injected|failures:|\"errors\"|\"refunds\"" "$OUT"/*.log
echo "overall: $([ $rc = 0 ] && echo OK || echo FAILED)"; exit $rc
