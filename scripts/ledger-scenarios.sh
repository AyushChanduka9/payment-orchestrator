#!/usr/bin/env bash
# Phase 6 exit check: runs all six scenarios live, with refunds, and verifies the books after each.
# Uses three throwaway stacks side by side (projects ledger1..3, own ports and volumes, removed at
# the end), so it takes about 25 minutes instead of 50. This checks correctness, not speed.
set -u
cd "$(dirname "$0")/.."
OUT=${OUT:-bench/results/phase6-ledger}
SEED=${SEED:-42}
mkdir -p "$OUT"
docker compose build -q || exit 1

empty_stack() { # waits until nothing is in flight, then clears the throwaway stack but keeps it warm
  local sql="select (select count(*) from payments where state in ('created','routing','attempt_pending','resolving'))
    + (select count(*) from refunds where state='pending') + (select count(*) from reversals where state='pending')"
  for _ in $(seq 1 60); do
    if [ "$($1 exec -T postgres psql -U payorch -d payorch -Atc "$sql")" = 0 ]; then
      # the ledger refuses TRUNCATE, so triggers are switched off for this one session
      $1 exec -T postgres psql -q -U payorch -d payorch -v ON_ERROR_STOP=1 -c "set session_replication_role = replica;
        truncate payments, payment_attempts, refunds, reversals, routing_decisions, idempotency_keys, outbox_events,
        inbound_webhook_events, ledger_journals, ledger_entries, settlement_files, recon_runs, recon_exceptions" &&
        $1 exec -T redis redis-cli flushall >/dev/null
      return
    fi
    sleep 2
  done
  return 1
}

lane() { # lane N SCENARIO...
  local n=$1 rc=0; shift
  export API_PORT=$((18080 + n)) WORKER_PORT=$((18180 + n)) SIM_PORT=$((14000 + n))
  export POSTGRES_PORT=$((15432 + n)) REDIS_PORT=$((16379 + n))
  export API=http://localhost:$API_PORT WORKER=http://localhost:$WORKER_PORT SIM=http://localhost:$SIM_PORT
  local dc="docker compose -p ledger$n"
  sleep $(((n - 1) * 80)) # one stack at a time: six cold JVMs at once starve each other
  $dc up -d --wait >/dev/null 2>&1 || { echo "ledger$n did not start"; $dc down -v >/dev/null 2>&1; return 1; }
  (cd simulator && corepack pnpm run drive steady --seed 1 --duration 45) > "$OUT/warmup-$n.log" 2>&1
  for s in "$@"; do
    empty_stack "$dc" || { echo "ledger$n: warm-up payments never settled"; rc=1; break; }
    { echo "== $s (seed $SEED)"
      (cd simulator && corepack pnpm run drive "$s" --seed "$SEED" --out "../$OUT/$s.json") || echo "  FAIL the driver reported errors"
      python scripts/verify-books.py "ledger$n"
    } > "$OUT/$s.log" 2>&1
    grep -q "^  FAIL" "$OUT/$s.log" && rc=1
    grep -q "^failures: 0" "$OUT/$s.log" || rc=1
  done
  $dc down -v >/dev/null 2>&1
  return $rc
}
lane 1 degradation steady & a=$!
lane 2 flapping cost-tradeoff & b=$!
lane 3 bank-outage ghost-storm & c=$!
rc=0; for p in $a $b $c; do wait $p || rc=1; done
grep -hE "^==|PASS|FAIL|^       |counts:|injected|failures:|\"errors\"|\"refunds\"" "$OUT"/*.log
echo "overall: $([ $rc = 0 ] && echo OK || echo FAILED)"; exit $rc
