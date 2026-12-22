"""Compares the latest simulator run with Postgres and Prometheus, charge by charge.

Usage: python scripts/compare-truth.py   (local stack with the observability profile running)
Only payments created since the run started are compared; older rows in the volume are ignored.
"""
import json
import os
import subprocess
import sys
import urllib.parse
import urllib.request

SIM = os.environ.get("SIM", "http://127.0.0.1:4000")
PROM = os.environ.get("PROM", "http://127.0.0.1:9090")


def get(url):
    with urllib.request.urlopen(url, timeout=30) as r:
        return r.read().decode()


def sql(q):
    out = subprocess.run(
        ["docker", "compose", "exec", "-T", "postgres", "psql", "-U", "payorch", "-d", "payorch", "-AtF", ","]
        + ["-c", q],
        check=True, capture_output=True, text=True,
    ).stdout
    return [line.split(",") for line in out.splitlines()]


drive = json.loads(get(f"{SIM}/sim/drive"))
if drive["phase"] != "done":
    sys.exit(f"the run is not finished (phase: {drive['phase']})")
since = f"created_at >= to_timestamp({drive['startedAtMs'] / 1000})"

truth = {}
for line in get(f"{SIM}/sim/ground-truth").splitlines():
    c = json.loads(line)
    truth[c["key"]] = c
db = {r[0]: r for r in sql(f"SELECT id, payment_id, state FROM payment_attempts WHERE {since}")}

if "--show" in sys.argv:
    print(json.dumps(next(iter(truth.values())), indent=1))
charged = {k for k, c in truth.items() if c["trueState"] == "succeeded"}
succeeded = {k for k, r in db.items() if r[2] == "succeeded"}
payments = dict(sql(f"SELECT state, count(*) FROM payments WHERE {since} GROUP BY 1"))
per_payment = {}
for k in charged & db.keys():
    per_payment[db[k][1]] = per_payment.get(db[k][1], 0) + 1

print(f"scenario {drive['scenario']}: {drive['sent']} sent, {drive['errors']} request errors, payments {payments}")
checks = {
    "every payment sent is in Postgres": sum(map(int, payments.values())) == drive["sent"],
    "every charge at a gateway belongs to an attempt": charged <= db.keys(),
    "attempts we call succeeded = attempts really charged": succeeded == charged,
    "no payment was charged twice": all(n == 1 for n in per_payment.values()),
}
res = json.loads(get(f"{PROM}/api/v1/query?" + urllib.parse.urlencode({"query": "sum by (state) (payments_total)"})))
metrics = {r["metric"]["state"]: r["value"][1] for r in res["data"]["result"] if r["value"][1] != "0"}
print(f"charged at the gateways: {len(charged)}, succeeded in Postgres: {len(succeeded)}, metrics since the API started: {metrics}")
for name, ok in checks.items():
    print("PASS" if ok else "FAIL", name)
sys.exit(0 if all(checks.values()) else 1)
