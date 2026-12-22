import path from 'node:path';
import { randomUUID } from 'node:crypto';
import { writeFile } from 'node:fs/promises';
import { quantileUpperBound, summarise, type Outcome } from './scenario/drive.js';
import { loadScenario } from './scenario/loader.js';
import { generateTraffic, type TrafficItem } from './scenario/traffic.js';

// Runs a scenario LIVE: starts it on the running simulator and sends its seeded traffic to the
// engine in real time. Usage: tsx src/drive-cli.ts <scenario> [--seed N] [--window SEC]
//   [--duration SEC] [--out FILE]   (--duration stops the traffic early, for short latency checks)
const args = process.argv.slice(2);
const name = args.find((a) => !a.startsWith('--'));
const flag = (f: string): string | undefined => {
  const i = args.indexOf(f);
  return i >= 0 ? args[i + 1] : undefined;
};
if (name === undefined) {
  console.error('usage: drive <scenario> [--seed N] [--window SEC] [--out FILE]');
  process.exit(2);
}

const api = process.env['API'] ?? 'http://localhost:8080';
const sim = process.env['SIM'] ?? 'http://localhost:4000';
const auth = `Bearer ${process.env['KEY'] ?? 'test_key_dev_merchant_1'}`;
const dir = path.resolve(process.env['SCENARIO_DIR'] ?? '../bench/scenarios');
const scenario = await loadScenario(dir, name);
const seed = Number(flag('--seed') ?? scenario.seed);
const windowSec = Number(flag('--window') ?? 30);
const durationMs = Number(flag('--duration') ?? scenario.durationSec) * 1000;
const run = randomUUID();

interface View {
  id: string;
  state: string;
  attempts: { gateway: string }[];
}

const sleep = (ms: number): Promise<void> => new Promise((r) => setTimeout(r, Math.max(0, ms)));
const outcomes: (Outcome & { id: string | null })[] = [];
let errors = 0;
let refunds = 0;

function post(urlPath: string, key: string, body: object): Promise<Response> {
  return fetch(`${api}${urlPath}`, {
    method: 'POST',
    headers: {
      authorization: auth,
      'content-type': 'application/json',
      'idempotency-key': `${run}-${key}`,
    },
    body: JSON.stringify(body),
    signal: AbortSignal.timeout(30_000),
  });
}

async function send(t: TrafficItem): Promise<void> {
  try {
    const res = await post('/v1/payments', t.reference, {
      amount_minor: t.amountMinor,
      currency: t.currency,
      method: t.method,
      instrument: t.instrument,
      customer_ref: t.reference,
    });
    if (!res.ok) throw new Error(`HTTP ${String(res.status)}`);
    const v = (await res.json()) as View;
    outcomes.push({
      atMs: t.atMs,
      id: v.id,
      firstGateway: v.attempts[0]?.gateway ?? null,
      state: v.state,
      attempts: v.attempts.length,
    });
    if (t.refund !== null && v.state === 'captured') {
      await sleep(t.refund.afterMs);
      const r = await post(`/v1/payments/${v.id}/refunds`, `rf-${t.reference}`, {
        amount_minor: t.refund.amountMinor,
      });
      if (!r.ok) throw new Error(`refund: HTTP ${String(r.status)}`);
      refunds++;
    }
  } catch (e) {
    errors++;
    if (errors <= 5) console.error(`${t.reference}: ${String(e)}`);
  }
}

const started = await fetch(`${sim}/sim/scenarios/${name}/start?seed=${String(seed)}`, {
  method: 'POST',
});
if (!started.ok) throw new Error(`cannot start scenario: HTTP ${String(started.status)}`);
const t0 = Date.now();
const inFlight: Promise<void>[] = [];
for (const t of generateTraffic(scenario, seed)) {
  if (t.atMs >= durationMs) break;
  await sleep(t0 + t.atMs - Date.now());
  inFlight.push(send(t));
}
await Promise.all(inFlight);

// Payments still being resolved get up to 90 s to settle (the resolution deadline is 60 s).
const settled = new Set(['captured', 'failed', 'needs_review', 'refunded']);
const until = Date.now() + 90_000;
for (;;) {
  const open = outcomes.filter((o) => !settled.has(o.state));
  if (open.length === 0 || Date.now() > until) break;
  await sleep(2000);
  for (const o of open) {
    const res = await fetch(`${api}/v1/payments/${String(o.id)}`, {
      headers: { authorization: auth },
    });
    if (!res.ok) continue;
    const v = (await res.json()) as View;
    o.state = v.state;
    o.attempts = v.attempts.length;
  }
}

const metrics = await (await fetch(`${api}/actuator/prometheus`)).text();
const states: Record<string, number> = {};
for (const o of outcomes) states[o.state] = (states[o.state] ?? 0) + 1;
const windows = summarise(outcomes, windowSec);
const result = {
  scenario: scenario.name,
  version: scenario.version,
  seed,
  payments: outcomes.length,
  errors,
  refunds,
  states,
  routingLatencyP99AtMostMs:
    (quantileUpperBound(metrics, 'routing_latency_seconds', 0.99) ?? NaN) * 1000,
  windows,
};
const pct = (x: number): string => `${(x * 100).toFixed(1)}%`.padStart(7);
console.log('  from  payments    alpha    beta   gamma  captured');
for (const w of windows) {
  console.log(
    `${String(w.fromSec).padStart(5)}s ${String(w.payments).padStart(8)}  ${pct(w.share['alpha'] ?? 0)} ${pct(w.share['beta'] ?? 0)} ${pct(w.share['gamma'] ?? 0)}   ${pct(w.capturedRate)}`,
  );
}
console.log(JSON.stringify({ ...result, windows: undefined }, null, 2));
const out = flag('--out');
if (out !== undefined) await writeFile(out, JSON.stringify(result, null, 2) + '\n');
if (errors > 0) process.exitCode = 1;
