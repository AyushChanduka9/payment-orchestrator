"""Chaos tests 1 and 2: `docker kill` (SIGKILL, no goodbye) on real processes under load.

1. The API dies with gateway calls in flight. Clients retry with the same Idempotency-Key.
2. The worker dies again and again while it publishes outbox events.

Expected: every payment settles once, nobody is charged twice, no event is lost.
A kill that hits nothing proves nothing, so the script also fails if no work was interrupted.

Usage: python scripts/chaos-kill.py [compose project]     env: API, SIM, WORKER, KEY
"""

import collections
import concurrent.futures
import json
import os
import pathlib
import random
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request

PROJECT = sys.argv[1] if len(sys.argv) > 1 else os.environ.get("COMPOSE_PROJECT_NAME", "payment-orchestrator")
API = os.environ.get("API", "http://127.0.0.1:8080")
SIM = os.environ.get("SIM", "http://127.0.0.1:4000")
WORKER = os.environ.get("WORKER", "http://127.0.0.1:8081")
KEY = os.environ.get("KEY", "test_key_dev_merchant_1")
ROOT = pathlib.Path(__file__).resolve().parent.parent
RUN = f"kill-{int(time.time())}"
failures = 0


def check(what, ok, detail=""):
    global failures
    failures += not ok
    print(f"  {'PASS' if ok else 'FAIL'} {what}" + (f" ({detail})" if detail != "" else ""), flush=True)


def compose(*args, stdin=None):
    cmd = ["docker", "compose", "-p", PROJECT, *args]
    r = subprocess.run(cmd, input=stdin, capture_output=True, text=True, encoding="utf8", cwd=ROOT)
    if r.returncode != 0:
        sys.exit(f"{' '.join(cmd)} failed: {r.stderr}")
    return r.stdout.strip()


def psql(sql):
    return compose("exec", "-T", "postgres", "psql", "-U", "payorch", "-d", "payorch", "-At", stdin=sql)


def http(method, url, body=None, headers=None, timeout=15):
    data = None if body is None else json.dumps(body).encode()
    headers = {**(headers or {}), **({"content-type": "application/json"} if body is not None else {})}
    req = urllib.request.Request(url, data, headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, r.read()
    except urllib.error.HTTPError as e:
        return e.code, e.read()
    except OSError:
        return 0, b""  # refused, reset or timed out


def pay(ref):
    """A client that behaves: on a lost connection, a 5xx or "in progress" it retries, same key."""
    body = {"amount_minor": 10000, "currency": "INR", "method": "card", "instrument": "411111", "customer_ref": ref}
    for n in range(1, 60):
        code, _ = http("POST", f"{API}/v1/payments", body, {"Authorization": f"Bearer {KEY}", "Idempotency-Key": ref})
        if code in (201, 202):
            return n
        time.sleep(1.5)
    return None


def simulator(latency, webhooks):
    code, answer = http("POST", f"{SIM}/sim/reset?seed=7")
    if code != 200:
        sys.exit(f"the simulator refused to reset: {answer}")
    for g in ("alpha", "beta", "gamma"):
        card = {"successRate": 1, "timeoutProb": 0, "ghostProb": 0, "latency": latency}
        code, answer = http("PUT", f"{SIM}/sim/gateways/{g}/config", {"methods": {"card": card}, "webhook": {"enabled": webhooks}})
        if code != 200:
            sys.exit(f"the simulator refused the configuration: {answer}")


def wait_until(what, done, seconds):
    end = time.time() + seconds
    while not done():
        if time.time() > end:
            print(f"  waited {seconds} s in vain for: {what}")
            return
        time.sleep(0.5)


def payments(where, prefix):
    return int(psql(f"SELECT count(*) FROM payments WHERE customer_ref LIKE '{prefix}-%' AND {where}"))


def settled(prefix, n):
    wait_until("every payment settled", lambda: payments("state NOT IN ('captured','failed','needs_review')", prefix) == 0, 90)
    check("one payment per key", payments("true", prefix) == n)
    check("every payment captured", payments("state = 'captured'", prefix) == n)


def kill_the_api():
    print("== 1. kill the API mid-attempt", flush=True)
    # Slow, so at the kill many charges are on their way. No webhooks: they arrive before the slow
    # answer and would settle the payments, and here only the status check may find the truth.
    simulator({"p50Ms": 2200, "p99Ms": 2800}, webhooks=False)
    prefix, n = f"{RUN}-api", 60
    api = compose("ps", "-q", "payments-api")
    in_flight = (
        "SELECT count(*) FROM payment_attempts a JOIN payments p ON p.id = a.payment_id"
        f" WHERE p.customer_ref LIKE '{prefix}-%' AND a.state = 'pending'"
    )
    with concurrent.futures.ThreadPoolExecutor(n) as pool:
        tries = [pool.submit(pay, f"{prefix}-{i}") for i in range(n)]
        # Payments stay in flight for about 2 s; wait until plenty are, then kill at once.
        wait_until("charges in flight", lambda: int(psql(in_flight)) >= 20, 30)
        subprocess.run(["docker", "kill", "--signal=KILL", api], check=True, capture_output=True)
        hit = psql(in_flight)
        check("the kill hit payments mid-attempt", int(hit) >= 10, hit)
        compose("start", "payments-api")
        tries = [t.result() for t in tries]
    check("every client got an answer in the end", None not in tries)
    check("clients had to retry", sum(t != 1 for t in tries if t) >= 10, sum(t != 1 for t in tries if t))
    settled(prefix, n)
    attempts = psql(
        "SELECT count(*) FROM payment_attempts a JOIN payments p ON p.id = a.payment_id"
        f" WHERE p.customer_ref LIKE '{prefix}-%'"
    )
    check("one attempt each: nothing was sent to a second gateway", int(attempts) == n, attempts)


def stream():
    lines = compose("exec", "-T", "redis", "redis-cli", "--raw", "XRANGE", "payorch.events", "-", "+").splitlines()
    return collections.Counter(b for a, b in zip(lines, lines[1:]) if a == "event_id")


def kill_the_worker():
    print("== 2. kill the worker while it publishes events", flush=True)
    simulator({"p50Ms": 20, "p99Ms": 60}, webhooks=True)
    prefix, kills = f"{RUN}-w", 0
    worker = compose("ps", "-q", "payments-worker")
    stop = threading.Event()
    sent = []

    def client(c):
        i = 0
        while not stop.is_set():
            ref = f"{prefix}-{c}-{i}"
            sent.append(ref)
            pay(ref)
            i += 1

    with concurrent.futures.ThreadPoolExecutor(8) as pool:
        clients = [pool.submit(client, c) for c in range(8)]
        for _ in range(3):
            wait_until("the worker is up", lambda: http("GET", f"{WORKER}/actuator/health", timeout=2)[0] == 200, 90)
            time.sleep(random.uniform(0.05, 1.5))  # events piled up while it was dead; hit it mid-batch
            subprocess.run(["docker", "kill", "--signal=KILL", worker], check=True, capture_output=True)
            kills += 1
            compose("start", "payments-worker")
        stop.set()
        for c in clients:
            c.result()
    print(f"  worker killed {kills} times during {len(sent)} payments")
    settled(prefix, len(sent))
    unpublished = "SELECT count(*) FROM outbox_events WHERE published_at IS NULL"
    wait_until("the outbox is empty", lambda: psql(unpublished) == "0", 60)
    check("no event is left unpublished", psql(unpublished) == "0")
    events = psql(
        "SELECT o.id FROM outbox_events o JOIN payments p ON p.id = o.aggregate_id"
        f" WHERE p.customer_ref LIKE '{prefix}-%'"
    ).split()
    seen = stream()
    check("every event reached the stream", all(seen[e] for e in events), f"{len(events)} events")
    again = sum(seen[e] > 1 for e in events)
    # At-least-once: a repeat is fine because it carries the same id, which consumers drop.
    print(f"  events delivered twice, each with the same event_id: {again}")


def invariants():
    """After each part: the simulator forgets the charges of the previous part when it is reset."""
    global failures
    failures += subprocess.run([sys.executable, str(ROOT / "scripts/check-invariants.py"), PROJECT]).returncode


kill_the_api()
invariants()
kill_the_worker()
invariants()
print(f"failures: {failures}")
sys.exit(1 if failures else 0)
