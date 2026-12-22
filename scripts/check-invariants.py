"""The invariant checker for a running stack: is every invariant of docs/SPEC.md true right now?

1. The engine's own books: db/checks/invariants.sql and db/checks/ledger.sql.
2. The engine against the truth. The simulator remembers what really happened to every charge, so
   this catches mistakes that look perfectly consistent from inside the engine.

It waits until nothing is in flight, then prints one line per check. Exit code 1 on any violation.

Usage: python scripts/check-invariants.py [compose project]     env: SIM, SETTLE_SECONDS (120)
Covers every payment made since the simulator last started or was reset; it forgets the rest.
"""

import collections
import json
import os
import pathlib
import subprocess
import sys
import time
import urllib.request

PROJECT = sys.argv[1] if len(sys.argv) > 1 else os.environ.get("COMPOSE_PROJECT_NAME", "payment-orchestrator")
SIM = os.environ.get("SIM", "http://127.0.0.1:4000")
ROOT = pathlib.Path(__file__).resolve().parent.parent
violations = 0


def psql(sql):
    cmd = ["docker", "compose", "-p", PROJECT, "exec", "-T", "postgres"]
    cmd += ["psql", "-U", "payorch", "-d", "payorch", "-At", "-F", "|", "-v", "ON_ERROR_STOP=1"]
    r = subprocess.run(cmd, input=sql, capture_output=True, text=True, encoding="utf8", cwd=ROOT)
    if r.returncode != 0:
        sys.exit(f"psql failed: {r.stderr}")
    return [line.split("|") for line in r.stdout.splitlines() if line]


def report(what, wrong):
    global violations
    wrong = list(wrong)
    violations += len(wrong)
    print(f"  {'FAIL' if wrong else 'ok  '} {what}" + (f": {len(wrong)}, e.g. {wrong[:3]}" if wrong else ""))


IN_FLIGHT = """SELECT (SELECT count(*) FROM payments WHERE state IN ('created','routing','attempt_pending','resolving'))
  + (SELECT count(*) FROM reversals WHERE state = 'pending') + (SELECT count(*) FROM refunds WHERE state = 'pending')"""

deadline = time.time() + float(os.environ.get("SETTLE_SECONDS", "120"))
while (left := int(psql(IN_FLIGHT)[0][0])) and time.time() < deadline:
    time.sleep(1)
if left:
    print(f"  note: {left} items still in flight after waiting")

for name in ("invariants", "ledger"):
    report(f"db/checks/{name}.sql", ["|".join(r) for r in psql((ROOT / f"db/checks/{name}.sql").read_text("utf8"))])

with urllib.request.urlopen(f"{SIM}/sim/ground-truth", timeout=60) as r:
    truth = {c["key"]: c for c in map(json.loads, filter(None, r.read().decode().splitlines()))}
if not truth:
    print("  note: the simulator has no charges, so there is nothing to compare")
    sys.exit(1 if violations else 0)

since = min(c["createdAtMs"] for c in truth.values()) / 1000 - 1
attempts = {
    a: (payment, gateway, state)
    for a, payment, gateway, state in psql(
        f"SELECT a.id, a.payment_id, a.gateway, a.state FROM payment_attempts a WHERE a.created_at >= to_timestamp({since - 60})"
    )
}
payments = {
    p: (float(created), state, int(amount), int(refunded))
    for p, created, state, amount, refunded in psql(
        f"""SELECT p.id, extract(epoch FROM p.created_at), p.state, p.amount_minor, coalesce(sum(r.amount_minor) FILTER (WHERE r.state = 'succeeded'), 0)
              FROM payments p LEFT JOIN refunds r ON r.payment_id = p.id
             WHERE p.created_at >= to_timestamp({since - 60}) GROUP BY p.id"""
    )
}

# A payment can be a moment older than its first charge.
seen = {attempts[k][0] for k in truth.keys() & attempts.keys()}
payments = {p: row[1:] for p, row in payments.items() if row[0] >= since or p in seen}

charged = {k for k, c in truth.items() if c["trueState"] == "succeeded"}


def returned(c):
    return c["amountMinor"] if "voidedAtMs" in c else sum(x["amountMinor"] for x in c["refunds"])


paid, kept = collections.Counter(), collections.Counter()
for k in charged & attempts.keys():
    c, payment = truth[k], attempts[k][0]
    paid[payment] += c["amountMinor"] - returned(c)
    kept[payment] += "voidedAtMs" not in c and returned(c) < c["amountMinor"]

believed = {a for a, (_, _, s) in attempts.items() if s in ("succeeded", "reversed")}
# A payment parked for a human is allowed to not know; that is what the state means.
parked = {a for a, (p, _, s) in attempts.items() if s == "unknown" and payments.get(p, ("",))[0] == "needs_review"}
report("every charge at a gateway belongs to one of our attempts", charged - attempts.keys())
report("every charge at a gateway is known to us", (charged & attempts.keys()) - believed - parked)
report("every charge we believe in really happened", {a for a in believed if attempts[a][0] in payments} - charged)
report("no customer is left paying twice", [p for p, n in kept.items() if n > 1])
want = {p: (amount - back if state == "captured" else 0) for p, (state, amount, back) in payments.items()}
report(
    "every customer paid exactly what we say",
    [f"{p}: paid {paid[p]}, we say {w}" for p, w in want.items() if paid[p] != w and payments[p][0] != "needs_review"],
)
twice = sum(1 for n in collections.Counter(attempts[k][0] for k in charged & attempts.keys()).values() if n > 1)
states = dict(collections.Counter(s for s, _, _ in payments.values()))
print(f"  {len(payments)} payments {states}, {len(charged)} real charges, {twice} charged twice and corrected")
print(f"invariant violations: {violations}")
sys.exit(1 if violations else 0)
