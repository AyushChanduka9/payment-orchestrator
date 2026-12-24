"""Puts the tables of section 9 into docs/RESULTS.md from bench/results/phase12. No number is typed by
hand: `python bench/report-failover-wait.py --write`. Without --write it only prints them."""

import json
import pathlib
import re
import statistics
import sys

sys.stdout.reconfigure(encoding="utf8")
ROOT = pathlib.Path(__file__).resolve().parent.parent
FILES = [json.loads(p.read_text("utf8")) for p in sorted((ROOT / "bench/results/phase12").glob("change-of-mind-*.json"))]
POLICIES = ("at-once", "wait-5", "wait-30", "learned")
NAMES = {"at-once": "believe at once", "wait-5": "wait 5 s", "wait-30": "wait 30 s", "learned": "learned"}
PHASES = {"learning": "0 to 400 s", "learned": "400 to 800 s", "after_alpha_changed": "after 800 s (alpha changed)"}


def table(head, rows):
    return "\n".join(["| " + " | ".join(map(str, r)) + " |" for r in (head, ["---"] * len(head), *rows)])


def runs(policy):
    return [r for f in FILES for r in f["runs"] if r["policy"] == policy]


def rate(groups):
    """Double charges per 1,000 failovers, all seeds together, with the counts behind it."""
    double, moved = sum(g["double_charges"] for g in groups), sum(g["failovers"] for g in groups)
    return f"{1000 * double / moved:.1f} ({double} of {moved:,})" if moved else "none"


def middle(values):
    """The middle one of the three seeds."""
    v = [x for x in values if x is not None]
    return f"{statistics.median(v):.1f}" if v else "-"


def overall():
    rows = [[NAMES[p], rate([r["all"] for r in rs]), " / ".join(str(r["customers_charged_twice"]) for r in rs),
             middle([r["all"]["wait_median"] for r in rs]), middle([r["all"]["wait_p95"] for r in rs]),
             " / ".join(f"{r['success_rate']:.2%}" for r in rs),
             sum(r["all"]["charged_during_the_wait"] for r in rs), sum(r["invariant_violations"] for r in rs)]
            for p in POLICIES if (rs := runs(p))]
    head = ["Policy", "Double charges per 1,000 failovers", "Customers charged twice, per seed", "Wait median s", "Wait p95 s",
            "Final success, per seed", "Late charges caught in the wait", "Invariant violations"]
    days = sorted({f["date"][:10] for f in FILES})
    commits = ", ".join(sorted({f"`{f['commit']}`" for f in FILES}))
    return table(head, rows) + f"\n\n`python bench/failover-wait.py`, commit {commits}, {' and '.join(days)}"


def by_gateway():
    rows = [[NAMES[p], g, *(f"{rate([r['per_phase'][n][g] for r in runs(p)])}, {middle([r['per_phase'][n][g]['wait_median'] for r in runs(p)])} s" for n in PHASES)]
            for g in ("alpha", "beta", "gamma") for p in POLICIES]
    return table(["Policy", "Gateway", *PHASES.values()], rows)


def chosen():
    rows = []
    for f in FILES:
        for r in f["runs"]:
            for key, steps in sorted(r.get("chosen_waits", {}).items()):
                rows.append([r["seed"], key.replace("_", " "), ", ".join(f"{s['wait']} s from {s['from_second']} s" for s in steps)])
    return table(["Seed", "Gateway and answer", "Chosen wait over time"], rows)


doc = ROOT / "docs/RESULTS.md"
text = doc.read_text("utf8")
for name, make in {"wait-overall": overall, "wait-gateways": by_gateway, "wait-chosen": chosen}.items():
    made = make()
    print(f"\n## {name}\n\n{made}")
    if "--write" in sys.argv:
        text, n = re.subn(rf"(<!-- {name} -->\n).*?(<!-- /{name} -->)", lambda m: m[1] + "\n" + made + "\n\n" + m[2], text, flags=re.S)
        if n != 1:
            sys.exit(f"no place for {name} in RESULTS.md")
if "--write" in sys.argv:
    doc.write_text(text, "utf8", newline="\n")
