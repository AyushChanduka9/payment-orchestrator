"""Throughput and latency of the whole engine on one machine (k6, open model).

  python bench/load-test.py steps              raise the rate until both targets are missed (~7 min)
  python bench/load-test.py hold --rate N      hold one rate for 5 minutes
  python bench/load-test.py overload --rate N  far above the limit, with and without early refusal
  python bench/load-test.py costs --rate N     what tracing and the ledger triggers cost

Every gateway answers after exactly 50 ms and always succeeds, so what is left is our own time:
  own time = k6's request time - 50 ms (database, routing, HTTP, queueing)
Targets: 99% of requests with an own time below 100 ms (the one planned) and below 250 ms (added
after the first runs on a laptop), with no errors and nothing refused.
k6, the simulator, Postgres and Redis share the machine with the engine. Run nothing else.
"""

import argparse
import json
import subprocess
import time

from stack import KEY, RESULTS, ROOT, Stack, facts, http, run, save

GATEWAY_MS = 50
TARGETS_MS = (100, 250)


def prepare(s):
    http("POST", f"{s.sim}/sim/reset?seed=1")
    same = {"successRate": 1, "timeoutProb": 0, "ghostProb": 0, "latency": {"p50Ms": GATEWAY_MS, "p99Ms": GATEWAY_MS}}
    for g in ("alpha", "beta", "gamma"):
        http("PUT", f"{s.sim}/sim/gateways/{g}/config", {"methods": {m: same for m in ("card", "upi", "netbanking")}})


def k6(s, rate, seconds, label):
    before = s.metrics()
    out = f"k6-{label.replace(' ', '-')}.json"
    RESULTS.mkdir(parents=True, exist_ok=True)
    cmd = ["docker", "run", "--rm", "--network", f"{s.name}_default", "-v", f"{ROOT.as_posix()}/bench/k6:/k6", "-w", "/k6"]
    for k, v in {"RATE": rate, "SECONDS": seconds, "RUN": f"{label.replace(' ', '-')}-{int(time.time())}", "KEY": KEY, "API": "http://payments-api:8080"}.items():
        cmd += ["-e", f"{k}={v}"]
    peak = {"waiting": 0}
    p = subprocess.Popen([*cmd, "grafana/k6:1.4.2", "run", "--quiet", "--no-usage-report", "--summary-mode=legacy", "--summary-export", f"/k6/{out}", "payments.js"],
                         stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf8", cwd=ROOT)
    cpu = []
    while p.poll() is None:
        stats = run(["docker", "stats", "--no-stream", "--format", "{{.Name}} {{.CPUPerc}}"], False).stdout.splitlines()
        cpu.append({n.replace(f"{s.name}-", "").rsplit("-", 1)[0]: float(c.rstrip("%")) for n, c in (x.split() for x in stats) if n.startswith(s.name)})
        try:
            m = s.metrics()
            peak["waiting"] = max(peak["waiting"], sum(v for k, v in m.items() if k.startswith("hikaricp_connections_pending")))
        except OSError:
            pass
    path = ROOT / "bench/k6" / out
    if not path.exists():
        raise SystemExit(f"k6 failed: {p.stdout.read()[-2000:]}")
    m = json.loads(path.read_text("utf8"))["metrics"]
    path.unlink()
    after = s.metrics()

    def d(prefix, *has):
        return sum(v - before.get(k, 0) for k, v in after.items() if k.startswith(prefix) and all(h in k for h in has))

    n = d("routing_latency_seconds_count")
    routing = {f"under_{ms}_ms": round(d("routing_latency_seconds_bucket", f'le="{ms / 1000}"') / n, 5) for ms in (1, 2, 3, 5, 10, 25)} if n else {}
    dur = m["http_req_duration"]
    count = m["http_reqs"]["count"]
    names = {k for c in cpu for k in c}
    r = {
        "rate": rate, "seconds": seconds, "requests": count,
        "per_second": round(m["http_reqs"]["rate"], 1),
        "failed": m.get("failed", {}).get("count", 0), "refused": m.get("refused", {}).get("count", 0),
        "not_sent": m.get("dropped_iterations", {}).get("count", 0),
        "request_ms": {k: round(dur[k], 1) for k in ("p(50)", "p(95)", "p(99)", "max")},
        "own_ms": {k: round(dur[k] - GATEWAY_MS, 1) for k in ("p(50)", "p(95)", "p(99)")},
        "routing": {"decisions": int(n), "mean_ms": round(1000 * d("routing_latency_seconds_sum") / n, 3) if n else None, **routing},
        "peak_waiting_for_db": int(peak["waiting"]),
        "cpu_percent_avg": {k: round(sum(c.get(k, 0) for c in cpu) / len(cpu)) for k in sorted(names)},
    }
    clean = not (r["failed"] or r["refused"] or r["not_sent"])
    r["targets_met_ms"] = [t for t in TARGETS_MS if clean and r["own_ms"]["p(99)"] < t]
    print(f"  {label:26} {rate:5}/s  sent {count:7}  own p50 {r['own_ms']['p(50)']:7} p99 {r['own_ms']['p(99)']:7} ms"
          f"  failed {r['failed']} refused {r['refused']} not sent {r['not_sent']}  met: {r['targets_met_ms'] or 'none'}", flush=True)
    return r


def up(s):
    s.up()
    prepare(s)
    k6(s, 30, 20, "warm-up 1")
    k6(s, 80, 150, "warm-up 2")  # the JVM needs over two minutes until its CPU use stops falling
    s.settle()


p = argparse.ArgumentParser()
p.add_argument("mode", choices=["steps", "hold", "overload", "costs"])
p.add_argument("--rate", type=int, default=100)
p.add_argument("--rates", default="40,60,80,100,120,140,160,180,200")
p.add_argument("--seconds", type=int)
a = p.parse_args()
result = {**facts(), "gateway_ms": GATEWAY_MS, "targets": f"p99 of own time below {TARGETS_MS} ms, no errors, nothing refused", "runs": []}
stack = Stack("load", 10000)
try:
    if a.mode in ("steps", "hold"):
        up(stack)
        for rate in [int(x) for x in a.rates.split(",")] if a.mode == "steps" else [a.rate]:
            result["runs"].append(k6(stack, rate, a.seconds or (30 if a.mode == "steps" else 300), f"{a.mode}-{rate}"))
            stack.settle()
            if not result["runs"][-1]["targets_met_ms"]:
                break
    if a.mode == "overload":
        for name, limit in (("no early refusal", 1_000_000), ("early refusal", 100)):
            stack.env["PAYORCH_OVERLOAD_MAX_WAITING_FOR_DB"] = str(limit)
            up(stack)
            result["runs"].append({"variant": name, **k6(stack, a.rate, a.seconds or 45, f"overload-{limit}")})
            stack.settle(300)
    if a.mode == "costs":
        def measure(variant, label):
            result["runs"].append({"variant": variant, **k6(stack, a.rate, a.seconds or 40, label)})

        up(stack)
        tables = ("ledger_journals", "ledger_entries")
        for n in range(3):  # alternating, so a slow moment does not hit only one variant
            measure("normal", f"normal-{n}")
            stack.sql("".join(f"ALTER TABLE {t} DISABLE TRIGGER USER;" for t in tables))
            measure("no ledger triggers", f"no-triggers-{n}")
            stack.sql("".join(f"ALTER TABLE {t} ENABLE TRIGGER USER;" for t in tables))
        for variant, env in (("no tracing agent", {"TRACING_AGENT": "false"}), ("traces exported to Tempo", {"TRACING_AGENT": "true", "TRACES_EXPORTER": "otlp"})):
            stack.settle()
            stack.env.update(env)
            if "TRACES_EXPORTER" in env:
                stack.up("tempo")
            up(stack)
            for n in range(3):
                measure(variant, f"{variant.replace(' ', '-')}-{n}")
    stack.settle(300)
    result["invariant_violations"], report = stack.invariants()
    print(report)
finally:
    stack.down()
print("written:", save(f"load-{a.mode}.json", result))
