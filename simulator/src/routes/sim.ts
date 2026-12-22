import type { FastifyInstance } from 'fastify';
import { z } from 'zod';
import { errorBody, gatewayParam } from '../model/api.js';
import { gatewayConfigSchema } from '../model/config.js';
import { settlementFaultsSchema } from '../gateway/settlement.js';
import { loadScenario, listScenarios } from '../scenario/loader.js';
import { startScenario } from '../scenario/runner.js';
import { groundTruthNdjson, summary, windows } from '../truth/truth.js';
import type { Simulator } from '../simulator.js';

interface Running {
  name: string;
  seed: number;
  startedAtMs: number;
  durationSec: number;
}

/** Control plane: scenarios, live config, reset and ground truth. */
export function simRoutes(app: FastifyInstance, sim: Simulator, scenarioDir: string): void {
  let running: Running | null = null;

  const statusBody = (): Record<string, unknown> => {
    const now = sim.clock.nowMs();
    const active = running !== null && now < running.startedAtMs + running.durationSec * 1000;
    return {
      seed: sim.seed,
      configVersion: sim.configVersion,
      scenario: running,
      active,
      nowMs: now,
    };
  };

  app.get('/sim/status', () => statusBody());

  app.get('/sim/scenarios', async () => ({ scenarios: await listScenarios(scenarioDir) }));

  app.post('/sim/scenarios/:name/start', async (req, reply) => {
    const name = (req.params as Record<string, string>)['name'] ?? '';
    let scenario;
    try {
      scenario = await loadScenario(scenarioDir, name);
    } catch (err) {
      return reply
        .code(404)
        .send(errorBody('scenario_not_found', `Cannot load scenario "${name}"`, String(err)));
    }
    const seedParam = (req.query as Record<string, unknown>)['seed'];
    const seed = seedParam === undefined ? scenario.seed : Number(seedParam);
    if (!Number.isInteger(seed) || seed < 0) {
      return reply
        .code(400)
        .send(errorBody('invalid_request', 'seed must be a non-negative integer'));
    }
    startScenario(sim, scenario, seed);
    running = { name, seed, startedAtMs: sim.clock.nowMs(), durationSec: scenario.durationSec };
    return reply.code(202).send(statusBody());
  });

  app.post('/sim/scenarios/:name/stop', () => {
    sim.clock.cancelAll();
    running = null;
    return statusBody();
  });

  app.post('/sim/reset', (req) => {
    const seedParam = (req.query as Record<string, unknown>)['seed'];
    const seed = seedParam === undefined ? sim.seed : Number(seedParam);
    sim.reset(Number.isInteger(seed) && seed >= 0 ? seed : sim.seed);
    running = null;
    return statusBody();
  });

  app.get('/sim/gateways/:gateway/config', (req, reply) => {
    const gw = gatewayParam.safeParse((req.params as Record<string, unknown>)['gateway']);
    if (!gw.success) return reply.code(404).send(errorBody('unknown_gateway', 'No such gateway'));
    return sim.config(gw.data);
  });

  app.put('/sim/gateways/:gateway/config', (req, reply) => {
    const gw = gatewayParam.safeParse((req.params as Record<string, unknown>)['gateway']);
    if (!gw.success) return reply.code(404).send(errorBody('unknown_gateway', 'No such gateway'));
    try {
      return sim.patchConfig(gw.data, req.body ?? {});
    } catch (err) {
      const details = err instanceof z.ZodError ? err.issues : String(err);
      return reply.code(400).send(errorBody('invalid_config', 'Config patch rejected', details));
    }
  });

  app.put('/sim/gateways/:gateway/settlement-faults', (req, reply) => {
    const gw = gatewayParam.safeParse((req.params as Record<string, unknown>)['gateway']);
    if (!gw.success) return reply.code(404).send(errorBody('unknown_gateway', 'No such gateway'));
    const faults = settlementFaultsSchema.safeParse(req.body ?? {});
    if (!faults.success) {
      return reply
        .code(400)
        .send(errorBody('invalid_request', 'Invalid settlement faults', faults.error.issues));
    }
    sim.gateways[gw.data].settlementFaults = faults.data;
    return faults.data;
  });

  /** Which charges the report for `date` lies about: the answer key for a reconciliation test. */
  app.get('/sim/gateways/:gateway/settlement-faults', (req, reply) => {
    const gw = gatewayParam.safeParse((req.params as Record<string, unknown>)['gateway']);
    if (!gw.success) return reply.code(404).send(errorBody('unknown_gateway', 'No such gateway'));
    const date = (req.query as Record<string, string | undefined>)['date'] ?? '';
    return { injected: sim.gateways[gw.data].settlement(date).injected };
  });

  app.get('/sim/config-schema', () => ({ keys: Object.keys(gatewayConfigSchema.shape) }));

  app.get('/sim/ground-truth', (_req, reply) =>
    reply.type('application/x-ndjson').send(groundTruthNdjson(sim)),
  );

  app.get('/sim/ground-truth/summary', (req) => {
    const windowSec = Number((req.query as Record<string, unknown>)['windowSec'] ?? 0);
    const base = summary(sim);
    return windowSec > 0
      ? { ...base, windows: windows(sim, running?.startedAtMs ?? 0, windowSec * 1000) }
      : base;
  });
}
