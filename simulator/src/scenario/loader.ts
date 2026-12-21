import { readFile, readdir } from 'node:fs/promises';
import path from 'node:path';
import { parseScenario, type Scenario } from './schema.js';

const NAME = /^[a-z0-9-]+$/;

export async function loadScenario(dir: string, name: string): Promise<Scenario> {
  // The name becomes part of a file path, so it is validated first (no path traversal).
  if (!NAME.test(name)) throw new Error(`invalid scenario name: ${name}`);
  const raw: unknown = JSON.parse(await readFile(path.join(dir, `${name}.json`), 'utf8'));
  const scenario = parseScenario(raw);
  if (scenario.name !== name)
    throw new Error(`scenario file ${name}.json declares name "${scenario.name}"`);
  return scenario;
}

export async function listScenarios(dir: string): Promise<string[]> {
  const files = await readdir(dir);
  return files
    .filter((f) => f.endsWith('.json'))
    .map((f) => f.slice(0, -'.json'.length))
    .filter((n) => NAME.test(n))
    .sort();
}
