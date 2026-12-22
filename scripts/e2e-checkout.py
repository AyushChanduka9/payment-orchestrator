"""Pays with every test card through the dashboard's checkout, on the running stack
(`make up-observability`), by card and by UPI, all at the same time. Compares the end of each
payment with what the card promises and with the simulator's own records. About 20 seconds."""

import json
import os
import sys
import time
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor

BASE = os.environ.get("DASHBOARD", "http://localhost:3000")
PRICE = 49_900

# card: (payment state, attempts in order, real charges ever made, reversals)
EXPECTED = {
    "ok": ("captured", ["succeeded"], 1, []),
    "declined": ("failed", ["declined"], 0, []),
    "down": ("captured", ["failed", "succeeded"], 1, []),
    "lost": ("captured", ["failed", "succeeded"], 1, []),
    "ghost": ("captured", ["succeeded"], 1, []),
    "double": ("captured", ["reversed", "succeeded"], 2, ["double_charge done"]),
}


def call(path, body=None):
    request = urllib.request.Request(
        BASE + path,
        data=None if body is None else json.dumps(body).encode(),
        headers={"content-type": "application/json", "origin": BASE},
    )
    with urllib.request.urlopen(request, timeout=30) as response:
        return json.load(response)


def look(key):
    """What happened, in the form of EXPECTED, plus the payment ids and the money still taken."""
    now = call(f"/api/checkout/{key}")
    story, charges = now["story"], now["charges"]
    if story is None:
        return None, None, 0
    seen = (
        story["payment"]["state"],
        [a["state"] for a in story["payment"]["attempts"]],
        sum(c["truth"] == "succeeded" for c in charges),
        [f"{r['reason']} {r['state']}" for r in story["reversals"]],
    )
    return seen, story["payment"]["id"], sum(c["kept_minor"] for c in charges)


def check(case):
    card, method = case
    order = {"key": str(uuid.uuid4()), "card": card, "method": method}
    start = time.time()
    first = call("/api/checkout", order)
    want = EXPECTED[card]
    seen = payment = None
    kept = 0
    while time.time() - start < 60:
        seen, payment, kept = look(order["key"])
        if seen == want:
            break
        time.sleep(0.5)
    took = time.time() - start
    problems = []
    if seen != want:
        problems.append(f"got {seen}, expected {want}")
    if kept != (0 if card == "declined" else PRICE):
        problems.append(f"the gateways kept {kept}")
    # The same order again: the same payment, and no new charge.
    again = call("/api/checkout", order)
    if not (again["id"] == first["id"] == payment) or look(order["key"])[0] != seen:
        problems.append("sending the order again changed something")
    print(f"{'FAIL' if problems else 'ok  '} {card:9} {method:5} {took:5.1f} s  {'; '.join(problems)}")
    return not problems


cases = [(card, method) for card in EXPECTED for method in ("card", "upi")]
with ThreadPoolExecutor(len(cases)) as pool:
    results = list(pool.map(check, cases))
print(f"{sum(results)} of {len(results)} as promised")
sys.exit(not all(results))
