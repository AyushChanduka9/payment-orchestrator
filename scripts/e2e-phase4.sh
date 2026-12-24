#!/usr/bin/env bash
# Phase 4 end-to-end check against the running compose stack (docker compose up -d --build).
# Drives the REAL simulator's failure modes and reads ground truth back from the simulator and
# Postgres. Prints observations; exits non-zero if an expectation fails. Needs curl and python.
# Expects alpha first, so start the stack with ROUTING_STRATEGY=static (adaptive routing would
# rightly avoid alpha after the first failures).
set -u
API=${API:-http://localhost:8080}
SIM=${SIM:-http://localhost:4000}
KEY=${KEY:-test_key_dev_merchant_1}
fails=0
psql() { docker compose exec -T postgres psql -U payorch -d payorch -At -c "$1"; }
card_ok='{"successRate":1,"timeoutProb":0,"ghostProb":0}'
# Every step starts with reliable gateways and then breaks only what it wants to test. With the normal
# failure rates, about one run in five failed by chance: the luck depends on the reference, which contains $$.
sim_reset() { curl -s -X POST "$SIM/sim/reset?seed=${1:-7}" -o /dev/null; patch alpha "$card_ok"; patch beta "$card_ok"; }
# patch GATEWAY 'JSON for methods.card' [webhook-json]
patch() {
  local gw=$1 card=$2 hook=${3:-}
  local body="{\"methods\":{\"card\":$card}"
  [ -n "$hook" ] && body="$body,\"webhook\":$hook"
  body="$body}"
  code=$(curl -s -X PUT "$SIM/sim/gateways/$gw/config" -H 'content-type: application/json' -d "$body" -o /dev/null -w '%{http_code}')
  [ "$code" = 200 ] || { echo "  FAIL simulator rejected patch for $gw ($code)"; fails=$((fails+1)); }
}
pay() { # pay <idem-key> -> prints "<http> <payment_id> <state>"
  curl -s -X POST "$API/v1/payments" -H "Authorization: Bearer $KEY" -H "Idempotency-Key: $1" \
    -H 'content-type: application/json' \
    -d "{\"amount_minor\":10000,\"currency\":\"INR\",\"method\":\"card\",\"instrument\":\"411111\",\"customer_ref\":\"e2e-$1\"}" \
    -w '\n%{http_code}' | python -c "
import sys,json
b,c=sys.stdin.read().rsplit('\n',1)
d=json.loads(b); print(c, d.get('id'), d.get('state'))"
}
wait_state() { # wait_state <payment_id> <state> <seconds>
  for _ in $(seq 1 "$3"); do
    [ "$(psql "select state from payments where id='$1'")" = "$2" ] && return 0; sleep 1
  done; return 1
}
attempts() { psql "select string_agg(gateway||':'||state, ' -> ' order by attempt_no) from payment_attempts where payment_id='$1'"; }
# real charges the simulator made for a customer_ref (ground truth, not what our DB believes)
true_charges() {
  curl -s "$SIM/sim/ground-truth" | python -c "
import sys,json
ref=sys.argv[1]
print(sum(1 for l in sys.stdin if l.strip() and json.loads(l).get('reference')==ref and json.loads(l).get('trueState')=='succeeded'))" "$1"
}
expect() { if [ "$2" = "$3" ]; then echo "  PASS $1"; else echo "  FAIL $1 (got '$2', want '$3')"; fails=$((fails+1)); fi; }

echo "== 1. baseline: alpha healthy"
sim_reset; id=$(pay "e2e-base-$$" | cut -d' ' -f2)
expect "captured" "$(psql "select state from payments where id='$id'")" captured
expect "attempts" "$(attempts $id)" "alpha:succeeded"

echo "== 2. alpha hard-down (soft failures): fail over to beta"
sim_reset; patch alpha '{"successRate":0,"declineShare":0}' >/dev/null
id=$(pay "e2e-failover-$$" | cut -d' ' -f2)
# The "failed" webhook can beat the HTTP answer. Then the webhook's thread does the failover and the
# merchant gets a 202 while beta is still being asked.
wait_state $id captured 10
expect "captured" "$(psql "select state from payments where id='$id'")" captured
expect "attempts" "$(attempts $id)" "alpha:failed -> beta:succeeded"
expect "exactly one real charge" "$(true_charges e2e-e2e-failover-$$)" 1

echo "== 3. ghost success on alpha, webhook OFF: only the resolver can find out"
sim_reset; patch alpha '{"successRate":1,"ghostProb":1,"timeoutProb":0}' '{"enabled":false}' >/dev/null
out=$(pay "e2e-ghost-$$"); id=$(echo $out | cut -d' ' -f2)
expect "202 resolving after read timeout" "$(echo $out | cut -d' ' -f1,3)" "202 resolving"
wait_state $id captured 40; expect "resolver captured it" "$(psql "select state from payments where id='$id'")" captured
expect "no failover" "$(attempts $id)" "alpha:succeeded"
expect "exactly one real charge" "$(true_charges e2e-e2e-ghost-$$)" 1

echo "== 4. lost request on alpha (never charged): resolver sees 404, then fails over"
sim_reset; patch alpha '{"successRate":1,"timeoutProb":1,"ghostProb":0}' >/dev/null
out=$(pay "e2e-lost-$$"); id=$(echo $out | cut -d' ' -f2)
expect "202 resolving" "$(echo $out | cut -d' ' -f1,3)" "202 resolving"
wait_state $id captured 60; expect "captured after confirmed not-charged" "$(psql "select state from payments where id='$id'")" captured
expect "attempts" "$(attempts $id)" "alpha:failed -> beta:succeeded"
expect "exactly one real charge" "$(true_charges e2e-e2e-lost-$$)" 1

echo "== 5. same Idempotency-Key retried: one payment, same answer"
sim_reset; k="e2e-idem-$$"; a=$(pay $k); b=$(pay $k)
expect "same payment" "$(echo $a | cut -d' ' -f2)" "$(echo $b | cut -d' ' -f2)"

echo "== 6. webhook chaos: every webhook duplicated, plus reordering; 10 ghost payments at once"
sim_reset; patch alpha '{"successRate":1,"ghostProb":1,"timeoutProb":0}' '{"enabled":true,"delay":{"p50Ms":200,"p99Ms":1000},"dropRate":0,"dupRate":1,"reorderWindowMs":800}' >/dev/null
tag="e2e-chaos-$$"
for i in $(seq 1 10); do pay "$tag-$i" >/dev/null & done; wait
sleep 20
expect "all 10 captured" "$(psql "select count(*) from payments where customer_ref like 'e2e-$tag-%' and state='captured'")" 10
expect "one captured event each (no double apply)" "$(psql "select count(*) from outbox_events o join payments p on p.id=o.aggregate_id where p.customer_ref like 'e2e-$tag-%' and o.event_type='payment.captured'")" 10
expect "one attempt each" "$(psql "select count(*) from payment_attempts a join payments p on p.id=a.payment_id where p.customer_ref like 'e2e-$tag-%'")" 10
expect "no reversal scheduled" "$(psql "select count(*) from reversals r join payments p on p.id=r.payment_id where p.customer_ref like 'e2e-$tag-%'")" 0
echo "   (simulator planned vs delivered webhooks)"; curl -s "$SIM/sim/ground-truth/summary" | python -c "import sys,json; print(json.load(sys.stdin)['byGateway']['alpha']['webhooks'])"

echo "== 7. a REAL double charge: alpha refuses, beta captures, then alpha charges after all"
sim_reset; patch alpha '{"successRate":1,"timeoutProb":0,"ghostProb":0,"rateLimit":{"rps":0.001,"burst":1}}'
pay "e2e-token-$$" >/dev/null # uses up alpha's only token, so the next charge gets a definite 429
id=$(pay "e2e-double-$$" | cut -d' ' -f2)
expect "failed over to beta" "$(attempts $id)" "alpha:failed -> beta:succeeded"
att=$(psql "select id from payment_attempts where payment_id='$id' and gateway='alpha'")
patch alpha '{"rateLimit":null}'
# The gateway now processes the charge it had refused, and tells us with its own signed webhook.
curl -s -X POST "$SIM/gateways/alpha/charges" -H "Idempotency-Key: $att" -H 'content-type: application/json' -o /dev/null \
  -d "{\"amount_minor\":10000,\"currency\":\"INR\",\"method\":\"card\",\"instrument\":\"411111\",\"reference\":\"e2e-e2e-double-$$\"}"
expect "the customer really was charged twice" "$(true_charges e2e-e2e-double-$$)" 2
for _ in $(seq 1 30); do [ "$(psql "select state from reversals where attempt_id='$att'")" = done ] && break; sleep 1; done
expect "double charge detected and reversed" "$(psql "select reason||' '||state from reversals where attempt_id='$att'")" "double_charge done"
expect "the first capture stands" "$(psql "select state from payments where id='$id'")" captured
expect "attempts" "$(attempts $id)" "alpha:reversed -> beta:succeeded"
expect "simulator really voided it" "$(curl -s "$SIM/sim/ground-truth/summary" | python -c "import sys,json; print(json.load(sys.stdin)['byGateway']['alpha']['voids'])")" 1
expect "events" "$(psql "select string_agg(event_type, ' ' order by created_at) from outbox_events where aggregate_id='$id' and event_type like 'payment.%charge%'")" "payment.double_charge_detected payment.charge_reversed"
expect "booked as owed to the customer, then returned" "$(psql "select string_agg(event, ' ' order by event) from ledger_journals where payment_id='$id'")" "capture capture_fee late_charge late_charge_fee late_charge_reversed"
expect "the books are correct" "$(docker compose exec -T postgres psql -U payorch -d payorch -At < db/checks/ledger.sql)" ""

echo "== 8. ground truth: charges the simulator really made"
curl -s "$SIM/sim/ground-truth/summary" | head -c 600; echo
echo "failures: $fails"; exit $fails
