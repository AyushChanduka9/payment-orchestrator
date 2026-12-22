"""Runs the same seeded scenarios with each routing strategy and measures what customers experienced.

  python bench/compare-strategies.py                          everything in RESULTS.md (~2 hours)
  python bench/compare-strategies.py degradation:42           one scenario and seed (~12 min)

The simulator decides every charge from (seed, gateway, order reference), so all three strategies
meet the same customers with the same luck. Each strategy has its own stack; the three run side by
side with Postgres in memory (see compose.memory-db.yml). Real time, so a repeat is statistically
equal but not identical to the last payment.
"""

import collections
import concurrent.futures
import json
import statistics
import sys
import time

from stack import GATEWAYS, ROOT, Stack, facts, http, save

STRATEGIES = {"static": 20000, "success-rate": 21000, "cost-aware": 22000}
DEFAULT = ["steady:42", "degradation:42", "flapping:42", "bank-outage:42", "ghost-storm:42", "cost-tradeoff:42",
           "degradation:43", "degradation:44", "cost-tradeoff:43", "cost-tradeoff:44"]

PAYMENTS = """
SELECT extract(epoch FROM p.created_at), p.state, p.amount_minor, p.method, first.gateway, n.attempts, n.unknown,
       coalesce(won.fee_minor, 0), coalesce(won.gateway, ''),
       coalesce(extract(epoch FROM n.settled_at - p.created_at), -1), n.succeeded
  FROM payments p
  LEFT JOIN payment_attempts first ON first.payment_id = p.id AND first.attempt_no = 1
  LEFT JOIN payment_attempts won ON won.id = p.captured_attempt_id
  LEFT JOIN LATERAL (SELECT count(*) AS attempts, count(*) FILTER (WHERE unknown_at IS NOT NULL) AS unknown,
                            max(completed_at) AS settled_at,
                            count(*) FILTER (WHERE attempt_no = 1 AND state = 'succeeded') AS succeeded
                       FROM payment_attempts a WHERE a.payment_id = p.id) n ON true
 ORDER BY 1"""


def rates(rows):
    """The figures for one group of payments."""
    won = [r for r in rows if r["captured"]]
    waits = sorted(r["wait"] for r in rows if r["wait"] >= 0)
    n = len(rows)
    return {
        "payments": n,
        "success_rate": round(len(won) / n, 5),
        "first_attempt_success_rate": round(sum(r["first_ok"] for r in rows) / n, 5),
        "failovers_per_1000": round(1000 * sum(max(0, r["attempts"] - 1) for r in rows) / n, 1),
        "unknown_per_1000": round(1000 * sum(r["unknown"] for r in rows) / n, 1),
        "fee_per_success_minor": round(statistics.mean(r["fee"] for r in won), 1) if won else None,
        "fee_percent_of_volume": round(100 * sum(r["fee"] for r in won) / sum(r["amount"] for r in won), 3) if won else None,
        "seconds_to_verdict_p95": round(waits[int(0.95 * (len(waits) - 1))], 2) if waits else None,
        "first_choice_share": {g: round(sum(r["first"] == g for r in rows) / n, 4) for g in GATEWAYS},
    }


def shift(rows, down_at, up_at, width=10):
    """When alpha's share of new payments left its normal level after `down_at`, and came back."""
    def share(t):  # over the last `width` seconds
        w = [r for r in rows if t - width <= r["t"] < t]
        return sum(r["first"] == "alpha" for r in w) / len(w) if len(w) >= 50 else None

    normal = [r for r in rows if 60 <= r["t"] < down_at]
    level = sum(r["first"] == "alpha" for r in normal) / len(normal)

    def first_time(start, end, ok):
        t = start + width  # the whole window lies after the event
        while t < end:
            s = share(t)
            if s is not None and ok(s):
                return round(t - start, 1)
            t += 0.5
        return None

    end = rows[-1]["t"]
    return {
        "normal_alpha_share": round(level, 3),
        "seconds_until_share_halved": first_time(down_at, up_at, lambda s: s < level / 2),
        "seconds_until_share_below_10_percent": first_time(down_at, up_at, lambda s: s < 0.10),
        "seconds_until_half_is_back": first_time(up_at, end, lambda s: s > level / 2),
        "seconds_until_80_percent_is_back": first_time(up_at, end, lambda s: s > 0.8 * level),
        "window_seconds": width,
    }


def one(stack, strategy, scenario, seed):
    stack.clear()
    driver = stack.drive(scenario, seed)
    started = json.loads(http("GET", f"{stack.sim}/sim/status"))["scenario"]["startedAtMs"] / 1000
    stack.settle()
    violations, report = stack.invariants()
    keys = ("t", "state", "amount", "method", "first", "attempts", "unknown", "fee", "won", "wait", "first_ok")
    rows = []
    for raw in stack.sql(PAYMENTS):
        r = dict(zip(keys, raw))
        r.update(t=float(r["t"]) - started, amount=int(r["amount"]), attempts=int(r["attempts"]), unknown=int(r["unknown"]),
                 fee=int(r["fee"]), wait=float(r["wait"]), first_ok=int(r["first_ok"]), captured=r["state"] in ("captured", "refunded"))
        rows.append(r)
    spec = json.loads((ROOT / f"bench/scenarios/{scenario}.json").read_text("utf8"))
    out = {
        "strategy": strategy, "scenario": scenario, "seed": seed, "request_errors": driver["errors"],
        "states": dict(collections.Counter(r["state"] for r in rows)),
        "reversals": dict(stack.sql("SELECT reason || ' ' || state, count(*) FROM reversals GROUP BY 1")),
        "invariant_violations": violations, "overall": rates(rows),
        "per_10_seconds": [
            {"from": t, "alpha_share": g["first_choice_share"]["alpha"], "success_rate": g["success_rate"]}
            for t in range(0, spec["durationSec"], 10)
            if (w := [r for r in rows if t <= r["t"] < t + 10]) and (g := rates(w))
        ],
    }
    events = spec["timeline"]
    if scenario == "degradation":
        down, up = events[0]["atSec"], events[1]["atSec"]
        out["during_degradation"] = rates([r for r in rows if down <= r["t"] < up])
        out["before_and_after"] = rates([r for r in rows if not down <= r["t"] < up])
        out["traffic_shift"] = shift(rows, down, up)
    o = out.get("during_degradation", out["overall"])
    print(f"  {scenario}:{seed} {strategy:13} success {out['overall']['success_rate']:.2%} (degraded {o['success_rate']:.2%})"
          f"  fee {out['overall']['fee_per_success_minor']}  failovers/1000 {out['overall']['failovers_per_1000']}"
          f"  errors {driver['errors']}  violations {violations}", flush=True)
    if violations:
        print(report, flush=True)
    return out


jobs = [j.split(":") for j in (sys.argv[1:] or DEFAULT)]
stacks = {s: Stack(f"cmp-{s}", off, s, ("docker-compose.yml", "bench/compose.memory-db.yml")) for s, off in STRATEGIES.items()}
bad = 0
try:
    for s in stacks.values():
        s.up()
    with concurrent.futures.ThreadPoolExecutor(3) as pool:
        list(pool.map(lambda s: s.drive("steady", 1, 60), stacks.values()))  # warm up the JVMs
        for scenario, seed in jobs:
            began = time.time()
            runs = list(pool.map(lambda kv: one(kv[1], kv[0], scenario, int(seed)), stacks.items()))
            bad += sum(r["invariant_violations"] != 0 or r["request_errors"] != 0 for r in runs)
            save(f"strategies/{scenario}-{seed}.json", {**facts(), "minutes": round((time.time() - began) / 60, 1), "runs": runs})
finally:
    for s in stacks.values():
        s.down()
print(f"runs with violations or request errors: {bad}")
sys.exit(1 if bad else 0)
