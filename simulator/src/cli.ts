import path from 'node:path';
import { loadScenario } from './scenario/loader.js';
import { runVirtual } from './scenario/runner.js';

// Usage: tsx src/cli.ts <scenario> [--seed N] [--dir DIR] [--hash-only] [--window SEC]
const args = process.argv.slice(2);
const name = args.find((a) => !a.startsWith('--'));
const flag = (f: string): string | undefined => {
  const i = args.indexOf(f);
  return i >= 0 ? args[i + 1] : undefined;
};

if (name === undefined) {
  console.error('usage: scenario <name> [--seed N] [--dir DIR] [--hash-only] [--window SEC]');
  process.exit(2);
}

const dir = path.resolve(flag('--dir') ?? process.env['SCENARIO_DIR'] ?? '../bench/scenarios');
const scenario = await loadScenario(dir, name);
const seedArg = flag('--seed');
const seed = seedArg === undefined ? scenario.seed : Number(seedArg);
if (!Number.isInteger(seed) || seed < 0) {
  console.error('--seed must be a non-negative integer');
  process.exit(2);
}

const run = runVirtual(scenario, seed, Number(flag('--window') ?? 60));
if (args.includes('--hash-only')) {
  console.log(`${scenario.name} seed=${String(seed)} hash=${run.hash}`);
} else {
  console.log(
    JSON.stringify(
      {
        scenario: scenario.name,
        version: scenario.version,
        seed,
        hash: run.hash,
        summary: run.summary,
        windows: run.windows,
      },
      null,
      2,
    ),
  );
}
