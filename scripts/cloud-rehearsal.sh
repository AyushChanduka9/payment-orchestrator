#!/usr/bin/env bash
# Rehearses the cloud deployment on this machine: see infra/compose.rehearsal.yml. Checks that the
# services refuse the published keys, then pays 20 times and checks the books, the events' way through
# SQS and the signed webhooks at the merchant. Own project and ports; deletes everything again.
set -euo pipefail
cd "$(dirname "$0")/.."
export MSYS_NO_PATHCONV=1
key() { python -c 'import secrets; print(secrets.token_hex(20))'; }
export R_ADMIN=$(key) R_DB=$(key) R_MERCHANT=$(key) R_SIGNING=$(key) R_ALPHA=$(key) R_BETA=$(key) R_GAMMA=$(key)
export API_PORT=19080 WORKER_PORT=19081 SIM_PORT=15000 POSTGRES_PORT=16432 REDIS_PORT=17379
export MERCHANT_JS='
const c=require("node:crypto"),seen=new Map();let bad=0;
require("node:http").createServer((q,s)=>{if(q.url==="/report")return s.end(JSON.stringify({events:seen.size,bad,captured:[...seen.values()].filter(t=>t==="payment.captured").length}));
let b="";q.on("data",d=>b+=d).on("end",()=>{const [,t,v]=/^t=(\d+),v1=(.*)$$/.exec(q.headers["x-payorch-signature"]??"")??[];
const good=c.createHmac("sha256",process.env.SECRET).update(t+"."+b).digest("hex")===v&&Math.abs(Date.now()/1000-t)<300;
if(good){const e=JSON.parse(b);seen.set(e.id,e.type)}else bad++;s.statusCode=good?200:401;s.end()})}).listen(9000)'
dc() { docker compose -p rehearsal -f docker-compose.yml -f infra/compose.rehearsal.yml "$@"; }
trap 'dc down -v >/dev/null 2>&1' EXIT
fail() { echo "FAILED: $1" >&2; dc logs --tail 40 payments-api payments-worker migrate >&2 || true; exit 1; }

echo "== a service with the published admin key must not start"
dc build -q
dc up -d --wait postgres redis >/dev/null 2>&1 && dc up -d sqs >/dev/null 2>&1 || fail "the data stores did not start"
out=$(dc run --rm --no-deps -e PAYORCH_ADMIN_KEY=admin_key_dev payments-worker 2>&1 || true)
grep -q "real secrets are required.*admin key" <<<"$out" || fail "it started, or failed for another reason: ${out: -600}"
echo "   refused"

echo "== with real keys everything starts"
dc up -d --wait payments-api payments-worker simulator merchant >/dev/null 2>&1 || fail "not healthy"

echo "== smoke test (the same one as after a real deploy)"
dc exec -T -e API=http://payments-api:8080 -e WORKER=http://payments-worker:8081 simulator node dist/smoke.js || fail "smoke test"

echo "== every event reached the merchant through the queue, once and correctly signed"
sql() { dc exec -T postgres psql -U payorch -At -c "$1"; }
for _ in $(seq 30); do
  open=$(sql "select (select count(*) from outbox_events where published_at is null) + (select count(*) from outbox_events) - (select count(*) from merchant_webhooks where state = 'delivered')")
  [ "$open" = 0 ] && break
  sleep 1
done
events=$(sql "select count(*) from outbox_events")
report=$(dc exec -T merchant wget -qO- http://127.0.0.1:9000/report)
echo "   $events events, the merchant says $report"
[ "$open" = 0 ] && grep -q "\"events\":$events,\"bad\":0" <<<"$report" || fail "events are missing"

echo "== the services really use the restricted user"
[ "$(sql "select string_agg(distinct usename, ',') from pg_stat_activity where application_name like 'PostgreSQL JDBC%'")" = payorch_app ] || fail "wrong database user"
echo "cloud rehearsal passed"
