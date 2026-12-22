import path from 'node:path';
import { writeFile } from 'node:fs/promises';
import { quantileUpperBound, summarise } from './scenario/drive.js';
import { LiveRun } from './scenario/live.js';
import { loadScenario } from './scenario/loader.js';
import { generateTraffic } from './scenario/traffic.js';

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
const key = process.env['KEY'] ?? 'test_key_dev_merchant_1';
const dir = path.resolve(process.env['SCENARIO_DIR'] ?? '../bench/scenarios');
const scenario = await loadScenario(dir, name);
const seed = Number(flag('--seed') ?? scenario.seed);
const windowSec = Number(flag('--window') ?? 30);
const durationMs = Number(flag('--duration') ?? scenario.durationSec) * 1000;

const started = await fetch(`${sim}/sim/scenarios/${name}/start?seed=${String(seed)}`, {
  method: 'POST',
});
if (!started.ok) throw new Error(`cannot start scenario: HTTP ${String(started.status)}`);
const run = new LiveRun({
  api,
  key,
  items: generateTraffic(scenario, seed).filter((t) => t.atMs < durationMs),
});
await run.start();
for (const p of run.problems) console.error(p);
const { outcomes, errors, refunds } = run;

const metrics = await (await fetch(`${api}/actuator/prometheus`)).text();
const states: Record<string, number> = {};
for (const o of outcomes) states[o.state] = (states[o.state] ?? 0) + 1;
const windows = summarise(outcomes, windowSec);
const p99 = (quantileUpperBound(metrics, 'routing_latency_seconds', 0.99) ?? NaN) * 1000;
const result = {
  scenario: scenario.name,
  version: scenario.version,
  seed,
  payments: outcomes.length,
  errors,
  refunds,
  states,
  // JSON has no infinity and would print null, which reads like "not measured".
  routingLatencyP99AtMostMs: p99 === Infinity ? 'above the largest bucket' : p99,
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
