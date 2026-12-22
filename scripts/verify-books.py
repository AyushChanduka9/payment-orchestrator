"""Checks the books of a running stack after a scenario (Phase 6 exit check).

1. Wait until nothing is in flight.
2. db/checks/ledger.sql must return no violation.
3. What the ledger says each gateway owes must equal the simulator's ground truth.
4. Reconciling the honest reports must find nothing.
5. Reports with injected mistakes must be caught: exactly the injected ones, each with its type.
6. With honest reports again, every exception must close.

Usage: python scripts/verify-books.py [compose project]   (env: SIM, WORKER, ADMIN_KEY)
"""

import collections
import datetime
import json
import os
import subprocess
import sys
import time
import urllib.request

PROJECT = sys.argv[1] if len(sys.argv) > 1 else "payment-orchestrator"
SIM = os.environ.get("SIM", "http://localhost:4000")
WORKER = os.environ.get("WORKER", "http://localhost:8081")
ADMIN = os.environ.get("ADMIN_KEY", "admin_key_dev")
GATEWAYS = ["alpha", "beta", "gamma"]
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TYPES = {
    "dropCharges": "missing_at_gateway",
    "alterAmounts": "amount_mismatch",
    "alterFees": "fee_mismatch",
    "failCharges": "status_mismatch",
    "phantomCharges": "missing_in_engine",
}
failures = 0


def check(what, got, want):
    global failures
    ok = got == want
    failures += not ok
    print(f"  {'PASS' if ok else 'FAIL'} {what}" + ("" if ok else f"\n       got  {got}\n       want {want}"))


def psql(sql):
    cmd = ["docker", "compose", "-p", PROJECT, "exec", "-T", "postgres"]
    cmd += ["psql", "-U", "payorch", "-d", "payorch", "-At", "-F", "|", "-v", "ON_ERROR_STOP=1"]
    r = subprocess.run(cmd, input=sql, capture_output=True, text=True, encoding="utf8", cwd=ROOT)
    if r.returncode != 0:
        sys.exit(f"psql failed: {r.stderr}")
    return [line for line in r.stdout.splitlines() if line]


def http(method, url, body=None, headers=None):
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(url, data=data, method=method, headers=headers or {})
    if data:
        req.add_header("content-type", "application/json")
    with urllib.request.urlopen(req, timeout=60) as res:
        return res.read().decode()


def reconcile(days):
    found = collections.Counter()
    for g in GATEWAYS:
        for d in days:
            url = f"{WORKER}/internal/recon/runs?gateway={g}&date={d}&grace_seconds=0"
            found.update(json.loads(http("POST", url, headers={"X-Admin-Key": ADMIN}))["exceptions"])
    return dict(found)


def truth():
    owed, charged = collections.Counter(), collections.Counter()
    for line in http("GET", f"{SIM}/sim/ground-truth").splitlines():
        r = json.loads(line) if line.strip() else None
        if not r or r["trueState"] != "succeeded":
            continue
        owed[r["gateway"]] += r["amountMinor"] - r["feeMinor"] - sum(x["amountMinor"] for x in r["refunds"])
        if "voidedAtMs" in r:
            owed[r["gateway"]] -= r["amountMinor"]
        elif sum(x["amountMinor"] for x in r["refunds"]) < r["amountMinor"]:
            charged[r["reference"]] += 1
    return {g: owed[g] for g in GATEWAYS}, sum(1 for n in charged.values() if n > 1)


IN_FLIGHT = """select (select count(*) from payments where state in ('created','routing','attempt_pending','resolving'))
  + (select count(*) from refunds where state='pending') + (select count(*) from reversals where state='pending')"""
deadline = time.time() + 240
quiet = 0
while quiet < 3 and time.time() < deadline:  # quiet for a while: late webhooks may start a reversal
    quiet = quiet + 1 if psql(IN_FLIGHT) == ["0"] else 0
    time.sleep(5)
check("nothing left in flight", psql(IN_FLIGHT), ["0"])

print(
    "  counts: "
    + ", ".join(
        psql(
            "select 'payments '||state||'='||count(*) from payments group by state"
            " union all select 'refunds '||state||'='||count(*) from refunds group by state"
            " union all select 'reversals '||reason||' '||state||'='||count(*) from reversals group by reason, state"
            " union all select 'ledger lines='||count(*) from ledger_entries order by 1"
        )
    )
)
with open(os.path.join(ROOT, "db", "checks", "ledger.sql"), encoding="utf8") as f:
    check("the ledger check finds no violation", psql(f.read())[:5], [])

owed, doubles = truth()
rows = psql(
    "select substr(account, 18), sum(case side when 'debit' then amount_minor else -amount_minor end)"
    " from ledger_entries where account like 'gateway_clearing:%' group by account"
)
ledger = {g: 0 for g in GATEWAYS} | {r.split("|")[0]: int(r.split("|")[1]) for r in rows}
check("each gateway owes what the ground truth says", ledger, owed)
check("nobody stays charged twice", doubles, 0)

first = datetime.date.fromisoformat(psql("select (min(created_at) at time zone 'UTC')::date from payments")[0])
last = datetime.datetime.now(datetime.timezone.utc).date()
days = [str(first + datetime.timedelta(n)) for n in range((last - first).days + 1)]
check("honest reports reconcile without differences", reconcile(days), {})

want = set()
for g in GATEWAYS:
    http("PUT", f"{SIM}/sim/gateways/{g}/settlement-faults", {fault: 1 for fault in TYPES})
    answer = json.loads(http("GET", f"{SIM}/sim/gateways/{g}/settlement-faults?date={days[0]}"))
    want |= {f"{g}|{TYPES[x['fault']]}|charge:{x['charge_id']}" for x in answer["injected"]}
reconcile(days[:1])
OPEN = "select gateway, exception_type, subject from recon_exceptions where resolved_at is null"
got = set(psql(OPEN))
print(f"  injected {len(want)} mistakes")
check("exactly the injected mistakes are found, each with its type", (sorted(got - want), sorted(want - got)), ([], []))
check("there was something to find", len(want) >= 10, True)

for g in GATEWAYS:
    http("PUT", f"{SIM}/sim/gateways/{g}/settlement-faults", {})
reconcile(days)
check("honest reports close every exception", psql(OPEN), [])
print(f"failures: {failures}")
sys.exit(1 if failures else 0)
