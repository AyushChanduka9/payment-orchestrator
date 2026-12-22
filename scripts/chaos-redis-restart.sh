#!/usr/bin/env bash
# Chaos test 6: Redis dies and comes back while payments are flowing. Needs the compose stack.
# Expected: every payment still settles, routing falls back to static priority and says so, routing
# uses live stats again afterwards, and no payment is charged twice.
set -u
API=${API:-http://localhost:8080}
SIM=${SIM:-http://localhost:4000}
KEY=${KEY:-test_key_dev_merchant_1}
RUN="chaos6-$$"
fails=0
mkdir -p "/tmp/$RUN" # one file per request: concurrent appends to one file lose lines
psql() { docker compose exec -T postgres psql -U payorch -d payorch -At -c "$1"; }
expect() { if [ "$2" = "$3" ]; then echo "  PASS $1"; else echo "  FAIL $1 (got '$2', want '$3')"; fails=$((fails+1)); fi; }
send() { # send FROM TO: ten payments a second
  for i in $(seq "$1" "$2"); do
    curl -s -m 20 -o /dev/null -w '%{http_code}\n' -X POST "$API/v1/payments" -H "Authorization: Bearer $KEY" \
      -H "Idempotency-Key: $RUN-$i" -H 'content-type: application/json' \
      -d "{\"amount_minor\":10000,\"currency\":\"INR\",\"method\":\"card\",\"instrument\":\"411111\",\"customer_ref\":\"$RUN-$i\"}" > "/tmp/$RUN/$i" &
    sleep 0.1
  done
}
decisions() { psql "select count(*) from routing_decisions d join payment_attempts a on a.id=d.attempt_id join payments p on p.id=a.payment_id where p.customer_ref like '$RUN-%' and $1"; }

curl -s -X POST "$SIM/sim/reset?seed=7" -o /dev/null
send 1 40
docker compose stop -t 1 redis >/dev/null 2>&1; echo "redis stopped"
send 41 100
docker compose start redis >/dev/null 2>&1; echo "redis started"
send 101 160
wait
sleep 8; after=$(psql "select now()")
send 161 180; wait
for _ in $(seq 1 30); do
  open=$(psql "select count(*) from payments where customer_ref like '$RUN-%' and state not in ('captured','failed')")
  [ "$open" = 0 ] && break; sleep 1
done
expect "every request was answered" "$(cat "/tmp/$RUN"/* | grep -c '^20[12]$')" 180
expect "every payment settled" "$open" 0
down=$(decisions "not d.stats_available")
expect "some decisions fell back to static priority" "$([ "$down" -gt 0 ] && echo yes)" yes
expect "fallback always chose the first untried gateway" "$(decisions "not d.stats_available and a.attempt_no=1 and d.gateway<>'alpha'")" 0
expect "live stats are used again" "$(decisions "not d.stats_available and d.created_at > '$after'")" 0
charges=$(curl -s "$SIM/sim/ground-truth" | python -c "
import sys,json,collections
c=collections.Counter()
for l in sys.stdin:
    if l.strip():
        r=json.loads(l)
        if r['reference'].startswith('$RUN-') and r['trueState']=='succeeded' : c[r['reference']]+=1
print(sum(1 for v in c.values() if v>1), sum(c.values()))")
expect "no payment charged twice" "${charges% *}" 0
expect "real charges match captured payments" "${charges#* }" "$(psql "select count(*) from payments where customer_ref like '$RUN-%' and state='captured'")"
echo "decisions without stats: $down of $(decisions true)"
rm -rf "/tmp/$RUN"
echo "failures: $fails"; exit $fails
