"""What the benchmark scripts share: a throwaway stack, SQL, HTTP and the facts about this run."""

import datetime
import json
import os
import pathlib
import platform
import re
import subprocess
import sys
import time
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
RESULTS = ROOT / "bench/results/phase9"
KEY = "test_key_dev_merchant_1"
GATEWAYS = ("alpha", "beta", "gamma")


def run(cmd, check=True, **kw):
    r = subprocess.run(cmd, capture_output=True, text=True, encoding="utf8", cwd=kw.pop("cwd", ROOT), **kw)
    if check and r.returncode != 0:
        sys.exit(f"{' '.join(map(str, cmd))} failed:\n{r.stdout[-1500:]}\n{r.stderr[-3000:]}")
    return r


def http(method, url, body=None, headers=None):
    data = None if body is None else json.dumps(body).encode()
    headers = {**(headers or {}), **({} if data is None else {"content-type": "application/json"})}
    with urllib.request.urlopen(urllib.request.Request(url, data, headers, method=method), timeout=60) as r:
        return r.read().decode()


class Stack:
    """One compose project with its own ports and volumes. Everything it creates is deleted again."""

    def __init__(self, name, offset, strategy="success-rate", files=("docker-compose.yml",), env=None):
        self.name = name
        self.files = [x for f in files for x in ("-f", f)]
        ports = {"API_PORT": 8080, "WORKER_PORT": 8081, "SIM_PORT": 4000, "POSTGRES_PORT": 5432, "REDIS_PORT": 6379}
        self.env = {**os.environ, **{k: str(v + offset) for k, v in ports.items()}, "ROUTING_STRATEGY": strategy, **(env or {})}
        self.api = f"http://127.0.0.1:{8080 + offset}"
        self.worker = f"http://127.0.0.1:{8081 + offset}"
        self.sim = f"http://127.0.0.1:{4000 + offset}"

    def compose(self, *args, check=True, stdin=None):
        return run(["docker", "compose", "-p", self.name, *self.files, *args], check, env=self.env, input=stdin).stdout

    def up(self, *services):
        self.compose("up", "-d", "--wait", *services)

    def down(self):
        self.compose("--profile", "*", "down", "-v", check=False)  # Tempo too, if it was started

    def sql(self, q):
        out = self.compose("exec", "-T", "postgres", "psql", "-U", "payorch", "-d", "payorch", "-AtF", "|", "-v", "ON_ERROR_STOP=1", stdin=q)
        return [line.split("|") for line in out.splitlines() if line]

    def drive(self, scenario, seed, duration=None):
        """The scenario's traffic in real time. Returns the driver's own summary."""
        cmd = ["corepack", "pnpm", "run", "drive", scenario, "--seed", str(seed)]
        if duration:
            cmd += ["--duration", str(duration)]
        r = run(cmd, check=False, cwd=ROOT / "simulator", env={**self.env, "API": self.api, "SIM": self.sim}, shell=os.name == "nt")
        found = re.search(r"^\{.*^\}", r.stdout, re.S | re.M)
        if not found:
            sys.exit(f"the driver failed: {r.stdout[-1000:]} {r.stderr[-1000:]}")
        return json.loads(found.group(0))

    def settle(self, seconds=150):
        q = """SELECT (SELECT count(*) FROM payments WHERE state IN ('created','routing','attempt_pending','resolving'))
          + (SELECT count(*) FROM refunds WHERE state='pending') + (SELECT count(*) FROM reversals WHERE state='pending')"""
        end = time.time() + seconds
        while int(self.sql(q)[0][0]):
            if time.time() > end:
                sys.exit(f"{self.name}: payments never settled")
            time.sleep(1)

    def clear(self):
        self.settle()
        # The ledger refuses TRUNCATE, so triggers are switched off for this one session.
        self.sql("""SET session_replication_role = replica;
            TRUNCATE gateway_refusals, gateway_evidence_since, merchant_webhooks, payments, payment_attempts, refunds, reversals, routing_decisions, idempotency_keys, outbox_events,
              inbound_webhook_events, ledger_journals, ledger_entries, settlement_files, recon_runs, recon_exceptions""")
        self.compose("exec", "-T", "redis", "redis-cli", "FLUSHALL")

    def invariants(self):
        """(number of violations, full report)"""
        r = run([sys.executable, "scripts/check-invariants.py", self.name], False, env={**self.env, "SIM": self.sim})
        found = re.search(r"^invariant violations: (\d+)", r.stdout, re.M)
        return (int(found.group(1)) if found else -1), r.stdout + r.stderr

    def metrics(self, service="api"):
        out = {}
        for line in http("GET", f"{getattr(self, service)}/actuator/prometheus").splitlines():
            if not line.startswith("#") and " " in line:
                k, v = line.rsplit(" ", 1)
                out[k] = float(v)
        return out


def facts():
    """Written into every result file, so that a number can always be traced back."""
    dirty = run(["git", "status", "--porcelain", "--", "libs", "services", "simulator/src", "db", "bench/scenarios", "docker-compose.yml"]).stdout.strip()
    info = json.loads(run(["docker", "info", "--format", "{{json .}}"]).stdout)
    return {
        "commit": run(["git", "rev-parse", "--short", "HEAD"]).stdout.strip() + ("+uncommitted" if dirty else ""),
        "date": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%MZ"),
        "hardware": f"{platform.processor() or platform.machine()}, {os.cpu_count()} threads; Docker: {info['NCPU']} CPUs, {info['MemTotal'] / 2**30:.1f} GB",
        "command": " ".join(["python", *(pathlib.Path(a).name if i == 0 else a for i, a in enumerate(sys.argv))]).replace("python ", "python bench/", 1),
    }


def save(name, data):
    path = RESULTS / name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, indent=1) + "\n", "utf8")
    return path
