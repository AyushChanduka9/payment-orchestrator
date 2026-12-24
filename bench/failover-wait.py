"""How long should a gateway's "not charged" stand before another gateway is tried? (D-079)

  python bench/failover-wait.py                     three seeds, four policies (~3.5 hours)
  python bench/failover-wait.py 42                  one seed (~75 min)
  python bench/failover-wait.py --smoke             two policies, 60 seconds of traffic; checks the script, not the engine

Policies: believe at once, wait 5 s, wait 30 s, learn the wait. They meet the same customers with the
same luck (the simulator decides from seed, gateway and reference). Postgres is in memory. The two
fixed waits run side by side, the other two alone: together those overloaded the laptop, and the
engine refused payments (503). A run with refused requests misses customers, so it is repeated alone,
whatever it measured, and the rejected attempt stays in the result file.

Each gateway is first choice for one payment method, with static routing, so that all three collect
evidence. Whether a customer was charged twice comes from the simulator's own records, not from us.
A refusal counts as kept after 60 s here instead of 10 minutes, so that learning fits into a run.
"""

import collections
import concurrent.futures
import json
import statistics
import sys
import time

from stack import GATEWAYS, ROOT, Stack, facts, http, save

POLICIES = {"at-once": ("fixed", 0), "wait-5": ("fixed", 5), "wait-30": ("fixed", 30), "learned": ("learned", 0)}
SMOKE = "--smoke" in sys.argv
SEEDS = [int(a) for a in sys.argv[1:] if a.isdigit()] or ([42] if SMOKE else [42, 43, 44])
PAIRS = [("wait-5", "learned")] if SMOKE else [("at-once",), ("learned",), ("wait-5", "wait-30")]
MAX_REPEATS = 2
SCENARIO = "change-of-mind"
SPEC = json.loads((ROOT / f"bench/scenarios/{SCENARIO}.json").read_text("utf8"))
CHANGE = SPEC["timeline"][0]["atSec"]
PHASES = {"learning": (0, 400), "learned": (400, CHANGE), "after_alpha_changed": (CHANGE, SPEC["durationSec"] + 60)}

FIRST_CHOICE = """BEGIN; UPDATE gateway_configs SET priority = priority + 10;
UPDATE gateway_configs SET priority = 1 WHERE (gateway, method) IN (('alpha','card'),('beta','upi'),('gamma','netbanking'));
UPDATE gateway_configs SET priority = priority - 9 WHERE priority > 10; COMMIT;"""

# One row per refusal. moved: another gateway was tried afterwards.
REFUSALS = """SELECT a.id, r.gateway, r.kind, extract(epoch FROM r.said_no_at), r.wait_seconds, r.wait_reason,
  coalesce(extract(epoch FROM r.believed_at - r.said_no_at), -1),
  (SELECT count(*) FROM payment_attempts n WHERE n.payment_id = a.payment_id AND n.attempt_no > a.attempt_no),
  (r.charged_at IS NOT NULL)::int
  FROM gateway_refusals r JOIN payment_attempts a ON a.id = r.attempt_id"""
PAYMENTS = """SELECT extract(epoch FROM p.created_at), p.state,
  coalesce((SELECT extract(epoch FROM max(completed_at) - p.created_at) FROM payment_attempts a WHERE a.payment_id = p.id AND a.id = p.captured_attempt_id), -1)
  FROM payments p"""


def p95(values):
    v = sorted(values)
    return round(v[int(0.95 * (len(v) - 1))], 1) if v else None


def summary(rows, double):
    """rows: refusals of one group; double: ids of attempts that charged a customer who also paid elsewhere."""
    moved = [r for r in rows if r["moved"]]
    twice = sum(r["id"] in double for r in rows)
    waits = [r["waited"] for r in moved]
    return {
        "refusals": len(rows), "failovers": len(moved), "double_charges": twice,
        "double_charges_per_1000_failovers": round(1000 * twice / len(moved), 1) if moved else None,
        "charged_during_the_wait": sum(r["charged"] and not r["moved"] for r in rows),
        "wait_median": round(statistics.median(waits), 1) if waits else None, "wait_p95": p95(waits),
    }


def one(policy, seed, offset):
    mode, fixed = POLICIES[policy]
    stack = Stack(f"wait-{policy}", offset, "static", ("docker-compose.yml", "bench/compose.memory-db.yml"),
                  {"FAILOVER_WAIT": mode, "FAILOVER_FIXED_WAIT": str(fixed), "FAILOVER_FOLLOW_UP": "60"})
    try:
        stack.up()
        stack.sql(FIRST_CHOICE)
        stack.drive("steady", 1, 60)  # warms up the JVMs, which also read the new priorities
        stack.clear()
        driver = stack.drive(SCENARIO, seed, 60 if SMOKE else None)
        started = json.loads(http("GET", f"{stack.sim}/sim/status"))["scenario"]["startedAtMs"] / 1000
        end = time.time() + 240
        while int(stack.sql("SELECT count(*) FROM gateway_refusals WHERE next_check_at IS NOT NULL")[0][0]):
            if time.time() > end:
                sys.exit(f"{policy}: the follow-up never finished")
            time.sleep(2)
        stack.settle()
        violations, report = stack.invariants()

        charges = collections.defaultdict(list)
        for line in http("GET", f"{stack.sim}/sim/ground-truth").splitlines():
            if line and (c := json.loads(line))["trueState"] == "succeeded":
                charges[c["reference"]].append(c)
        # Of two charges, the one that the gateway had denied is the unwanted one.
        double = {c["key"] for cs in charges.values() if len(cs) > 1 for c in cs if c["decision"].endswith("_then_charged")}
        customers = sum(len(cs) > 1 for cs in charges.values())

        keys = ("id", "gateway", "kind", "t", "wait", "reason", "waited", "moved", "charged")
        rows = []
        for raw in stack.sql(REFUSALS):
            r = dict(zip(keys, raw))
            r.update(t=float(r["t"]) - started, wait=int(r["wait"]), waited=float(r["waited"]), moved=int(r["moved"]) > 0, charged=r["charged"] == "1")
            rows.append(r)
        paid = [(float(t) - started, state, float(took)) for t, state, took in stack.sql(PAYMENTS)]
        out = {
            "policy": policy, "seed": seed, "request_errors": driver["errors"], "invariant_violations": violations,
            "payments": len(paid), "success_rate": round(sum(s in ("captured", "refunded") for _, s, _ in paid) / len(paid), 5),
            "states": dict(collections.Counter(s for _, s, _ in paid)),
            "seconds_to_capture_p95": p95([took for _, _, took in paid if took >= 0]),
            "customers_charged_twice": customers,
            "reversals": dict(stack.sql("SELECT reason || ' ' || state, count(*) FROM reversals GROUP BY 1")),
            "all": summary(rows, double),
            "per_gateway": {g: summary([r for r in rows if r["gateway"] == g], double) for g in GATEWAYS},
            "per_phase": {n: {g: summary([r for r in rows if r["gateway"] == g and a <= r["t"] < b], double) for g in GATEWAYS}
                          for n, (a, b) in PHASES.items()},
        }
        if mode == "learned":
            waits = {}
            for r in sorted(rows, key=lambda r: r["t"]):  # every change of the chosen wait
                seen = waits.setdefault(f"{r['gateway']} {r['kind']}", [])
                if not seen or seen[-1]["wait"] != r["wait"]:
                    seen.append({"from_second": round(r["t"]), "wait": r["wait"], "why": r["reason"]})
            out["chosen_waits"] = waits
        a = out["all"]
        print(f"  seed {seed} {policy:8} double/1000 failovers {a['double_charges_per_1000_failovers']}  wait median {a['wait_median']} s p95 {a['wait_p95']} s"
              f"  success {out['success_rate']:.2%}  failovers {a['failovers']}  errors {driver['errors']}  violations {violations}", flush=True)
        if violations:
            print(report, flush=True)
        return out
    finally:
        stack.down()


def complete(policy, seed, first):
    """Repeats a run that lost requests. The rule looks only at the errors, never at the result."""
    result, rejected = first, []
    while result["request_errors"] and len(rejected) < MAX_REPEATS:
        print(f"  seed {seed} {policy}: {result['request_errors']} requests lost, repeating it alone", flush=True)
        rejected.append(result)
        result = one(policy, seed, 23000)
    return result, rejected


bad = 0
for seed in SEEDS:
    began = time.time()
    runs, rejected = [], []
    for pair in PAIRS:
        with concurrent.futures.ThreadPoolExecutor(2) as pool:
            firsts = list(pool.map(lambda x: one(x[1], seed, 23000 + 1000 * x[0]), enumerate(pair)))
        for policy, first in zip(pair, firsts):
            run, lost = complete(policy, seed, first)
            runs.append(run)
            rejected += lost
    bad += sum(r["invariant_violations"] != 0 or r["request_errors"] != 0 for r in runs)
    name = "smoke" if SMOKE else f"{SCENARIO}-{seed}"
    save(f"../phase12/{name}.json", {**facts(), "minutes": round((time.time() - began) / 60, 1), "runs": runs, "rejected_runs": rejected})
print(f"runs with violations or request errors: {bad}")
sys.exit(1 if bad else 0)
