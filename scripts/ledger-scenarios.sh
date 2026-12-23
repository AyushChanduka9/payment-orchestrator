#!/usr/bin/env bash
# Phase 6 exit check: runs all six scenarios live, with refunds, and verifies the books after each.
# Uses one throwaway stack (project "ledger", own ports and volume, removed at the end), so your
# local stack is untouched. The scenarios run one after another, about 55 minutes in all: several
# stacks at once compete for one disk and requests start to time out (D-053).
# Usage: scripts/ledger-scenarios.sh [scenario...]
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
        truncate gateway_refusals, gateway_evidence_since, merchant_webhooks, payments, payment_attempts, refunds, reversals, routing_decisions, idempotency_keys, outbox_events,
        inbound_webhook_events, ledger_journals, ledger_entries, settlement_files, recon_runs, recon_exceptions" &&
        $1 exec -T redis redis-cli flushall >/dev/null
      return
    fi
    sleep 2
  done
  return 1
}

export API_PORT=18080 WORKER_PORT=18081 SIM_PORT=14000 POSTGRES_PORT=15432 REDIS_PORT=16379
export API=http://localhost:$API_PORT WORKER=http://localhost:$WORKER_PORT SIM=http://localhost:$SIM_PORT
dc="docker compose -p ledger"
trap '$dc down -v >/dev/null 2>&1' EXIT
$dc up -d --wait >/dev/null 2>&1 || { echo "the stack did not start"; exit 1; }
# Warm up first: a cold JVM is a different subject.
(cd simulator && corepack pnpm run drive steady --seed 1 --duration 45) > "$OUT/warmup.log" 2>&1

[ $# -gt 0 ] || set -- steady degradation flapping bank-outage ghost-storm cost-tradeoff
rc=0
for s in "$@"; do
  empty_stack "$dc" || { echo "payments never settled before $s"; rc=1; break; }
  { echo "== $s (seed $SEED)"
    (cd simulator && corepack pnpm run drive "$s" --seed "$SEED" --out "../$OUT/$s.json") || echo "  FAIL the driver reported errors"
    # First: verify-books injects mistakes into the settlement reports.
    python scripts/check-invariants.py ledger
    python scripts/verify-books.py ledger
  } > "$OUT/$s.log" 2>&1
  grep -q "^  FAIL" "$OUT/$s.log" && rc=1
  grep -q "^failures: 0" "$OUT/$s.log" || rc=1
  grep -q "^invariant violations: 0" "$OUT/$s.log" || rc=1
  grep -E "^==|PASS|FAIL|^       |counts:|injected|failures:|violations:|\"errors\"|\"refunds\"" "$OUT/$s.log"
done
rm -f "$OUT/warmup.log"
echo "overall: $([ $rc = 0 ] && echo OK || echo FAILED)"; exit $rc
