"""Prints every table of docs/RESULTS.md from the raw files in bench/results/phase9. No number in that
document is typed by hand: `python bench/report.py --write` puts the tables between its markers."""

import json
import pathlib
import re
import statistics
import sys

sys.stdout.reconfigure(encoding="utf8")
ROOT = pathlib.Path(__file__).resolve().parent.parent
RAW = ROOT / "bench/results/phase9"
ORDER = ("static", "success-rate", "cost-aware")


def load(name):
    return json.loads((RAW / name).read_text("utf8"))


def table(head, rows):
    return "\n".join(["| " + " | ".join(map(str, r)) + " |" for r in (head, ["---"] * len(head), *rows)])


def source(d):
    return f"\n\n`{d['command']}`, commit `{d['commit']}`, {d['date'][:10]}"


def steps():
    d = load("load-steps.json")
    rows = [[r["rate"], r["own_ms"]["p(50)"], r["own_ms"]["p(95)"], r["own_ms"]["p(99)"],
             "yes" if 100 in r["targets_met_ms"] else "no", "yes" if 250 in r["targets_met_ms"] else "no",
             r["cpu_percent_avg"]["payments-api"], r["cpu_percent_avg"]["postgres"]] for r in d["runs"]]
    return table(["Payments/s", "p50 ms", "p95 ms", "p99 ms", "p99 < 100", "p99 < 250", "API CPU %", "Postgres CPU %"], rows) + source(d)


def hold():
    d = load("load-hold.json")
    r = d["runs"][0]
    return table(["Payments/s", "Minutes", "Sent", "p50 ms", "p95 ms", "p99 ms", "Failed", "Refused", "Invariant violations"],
                 [[r["rate"], 5, r["requests"], *(r["own_ms"][f"p({p})"] for p in (50, 95, 99)), r["failed"], r["refused"], d["invariant_violations"]]]) + source(d)


def routing():
    d = load("load-steps.json")
    rows = [[r["rate"], r["routing"]["decisions"], r["routing"]["mean_ms"], f"{r['routing']['under_3_ms']:.1%}",
             f"{r['routing']['under_5_ms']:.1%}", f"{r['routing']['under_10_ms']:.1%}",
             "yes" if r["routing"]["under_5_ms"] >= 0.99 else "**no**"] for r in d["runs"]]
    return table(["Payments/s", "Decisions", "Mean ms", "Under 3 ms", "Under 5 ms", "Under 10 ms", "p99 under 5 ms"], rows) + source(d)


def overload():
    d = load("load-overload.json")
    rows = [[r["variant"], r["rate"], r["requests"], r["refused"], r["failed"], r["not_sent"], *(r["own_ms"][f"p({p})"] for p in (50, 99))] for r in d["runs"]]
    return table(["Variant", "Offered/s", "Sent", "Refused with 503", "Failed", "Client could not send", "p50 ms", "p99 ms"], rows) + source(d)


def costs():
    d = load("load-costs.json")
    groups = {}
    for r in d["runs"]:
        groups.setdefault(r["variant"], []).append(r)
    def spread(rs, f):
        v = [f(r) for r in rs]
        return f"{statistics.median(v):.0f} ({min(v):.0f} to {max(v):.0f})"
    rows = [[k, spread(rs, lambda r: r["own_ms"]["p(50)"]), spread(rs, lambda r: r["own_ms"]["p(99)"]),
             spread(rs, lambda r: r["cpu_percent_avg"]["payments-api"]), spread(rs, lambda r: r["cpu_percent_avg"]["postgres"])] for k, rs in groups.items()]
    return f"Median of three runs at {d['runs'][0]['rate']}/s (lowest to highest):\n\n" + table(["Variant", "p50 ms", "p99 ms", "API CPU %", "Postgres CPU %"], rows) + source(d)


def scenario_files(name):
    return [load(f"strategies/{p.name}") for p in sorted((RAW / "strategies").glob(f"{name}-*.json"), key=lambda p: int(p.stem.rsplit("-", 1)[1]))]


def runs_source():
    ds = [load(f"strategies/{p.name}") for p in sorted((RAW / "strategies").glob("*.json"))]
    unique = {source(d) for d in ds}
    if len(unique) != 1:
        sys.exit(f"the strategy files come from different runs: {unique}")
    return unique.pop()


def pct(x):
    return "-" if x is None else f"{x:.2%}"


def strategies():
    rows = []
    for name in ("steady", "degradation", "flapping", "bank-outage", "ghost-storm", "cost-tradeoff"):
        for d in scenario_files(name):
            for r in sorted(d["runs"], key=lambda r: ORDER.index(r["strategy"])):
                o = r["overall"]
                rows.append([name, r["seed"], r["strategy"], o["payments"], pct(o["success_rate"]), pct(o["first_attempt_success_rate"]),
                             o["fee_per_success_minor"], o["failovers_per_1000"], r["invariant_violations"]])
    return table(["Scenario", "Seed", "Strategy", "Payments", "Success", "First try", "Fee per success (paise)", "Failovers / 1,000", "Violations"], rows) + runs_source()


def degradation():
    rows = []
    for d in scenario_files("degradation"):
        for r in sorted(d["runs"], key=lambda r: ORDER.index(r["strategy"])):
            b, a = r["during_degradation"], r["before_and_after"]
            rows.append([r["seed"], r["strategy"], pct(b["success_rate"]), pct(b["first_attempt_success_rate"]), b["failovers_per_1000"],
                         b["seconds_to_verdict_p95"], pct(a["success_rate"])])
    return table(["Seed", "Strategy", "Success while alpha is bad", "First try", "Failovers / 1,000", "p95 seconds to a verdict", "Success before and after"], rows) + runs_source()


def recovery():
    rows = []
    for d in scenario_files("degradation"):
        for r in sorted(d["runs"], key=lambda r: ORDER.index(r["strategy"])):
            t = r["traffic_shift"]
            show = lambda v: "never" if v is None else v
            rows.append([r["seed"], r["strategy"], f"{t['normal_alpha_share']:.0%}", show(t["seconds_until_share_halved"]), show(t["seconds_until_share_below_10_percent"]),
                         show(t["seconds_until_half_is_back"]), show(t["seconds_until_80_percent_is_back"])])
    return table(["Seed", "Strategy", "Alpha's normal share", "s until halved", "s until below 10%", "s until half is back", "s until 80% is back"], rows) + runs_source()


def money():
    rows = []
    for name in ("steady", "degradation", "flapping", "bank-outage", "ghost-storm", "cost-tradeoff"):
        for d in scenario_files(name):
            rows.append([name, d["runs"][0]["seed"], sum(r["overall"]["payments"] for r in d["runs"]),
                         round(statistics.mean(r["overall"]["unknown_per_1000"] for r in d["runs"]), 1),
                         sum(int(n) for r in d["runs"] for k, n in r["reversals"].items()),
                         sum(int(n) for r in d["runs"] for k, n in r["reversals"].items() if k.endswith(" done")),
                         sum(r["states"].get("needs_review", 0) for r in d["runs"]), sum(r["invariant_violations"] for r in d["runs"])])
    return table(["Scenario", "Seed", "Payments (3 strategies)", "Uncertain charges / 1,000", "Unwanted charges found", "of these reversed", "Left for a human", "Invariant violations"], rows) + runs_source()


TABLES = {f.__name__: f for f in (steps, hold, routing, overload, costs, strategies, degradation, recovery, money)}
if __name__ == "__main__":
    doc = ROOT / "docs/RESULTS.md"
    text = doc.read_text("utf8") if "--write" in sys.argv else None
    for name, make in TABLES.items():
        body = make()
        if text is None:
            print(f"## {name}\n\n{body}\n")
        else:
            text, n = re.subn(rf"(<!-- {name} -->\n).*?(\n<!-- /{name} -->)", lambda m: m[1] + body + m[2], text, flags=re.S)
            if n != 1:
                sys.exit(f"docs/RESULTS.md has no place for {name}")
    if text is not None:
        doc.write_text(text, "utf8", newline="\n")
        print("docs/RESULTS.md updated")
