#!/usr/bin/env bash
# What tracing costs per request, and that payments survive the trace store being down.
# Same traffic (same seed, so the same gateway delays) with export on, on with Tempo stopped, and off.
# "own time" = whole request minus the gateway calls inside it: the part tracing can slow down.
# Uses the local stack; about 5 minutes. Indicative only: one laptop, one run per mode.
set -eu
cd "$(dirname "$0")/.."
API=${API:-http://localhost:8080}
snap() { curl -s "$API/actuator/prometheus"; }
drive() { (cd simulator && corepack pnpm run drive steady --seed "$1" --duration "$2" 2>&1 | grep -E "Error|\"errors\"") || true; }
measure() { # measure <label>
  snap > "$T/a"; drive 5 60 > "$T/errors"; snap > "$T/b"
  python - "$1" "$T/a" "$T/b" "$T/errors" <<'PY'
import re,sys
def load(p):
    out={}
    for l in open(p,encoding='utf8'):
        if l.startswith('#') or ' ' not in l: continue
        k,v=l.rsplit(' ',1)
        try: out[k]=float(v)
        except ValueError: pass
    return out
a,b=load(sys.argv[2]),load(sys.argv[3])
d=lambda name,*has: sum(v-a.get(k,0) for k,v in b.items() if k.startswith(name+'{') and all(h in k for h in has))
post=('uri="/v1/payments"','method="POST"')
n=d('http_server_requests_seconds_count',*post); t=d('http_server_requests_seconds_sum',*post)
g=d('attempt_latency_seconds_sum'); r=d('routing_latency_seconds_count'); ok=d('routing_latency_seconds_bucket','le="0.005"')
errors=re.findall(r'"errors": (\d+)',open(sys.argv[4]).read())
print(f'{sys.argv[1]:24} {int(n)} requests, errors {errors[0] if errors else "?"}, own time {1000*(t-g)/n:.1f} ms, routing within 5 ms {100*ok/r:.1f}%')
PY
}
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
up() { TRACES_EXPORTER=$1 docker compose up -d --wait payments-api payments-worker >/dev/null 2>&1; drive 3 45 >/dev/null; }
up otlp;  measure "export on"
docker compose --profile observability stop tempo >/dev/null 2>&1; measure "export on, Tempo down"
docker compose --profile observability start tempo >/dev/null 2>&1
up none;  measure "export off"
