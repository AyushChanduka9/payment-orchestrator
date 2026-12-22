import type { FastifyInstance } from 'fastify';
import { z } from 'zod';
import { errorBody, gatewayParam } from '../model/api.js';
import { gatewayConfigSchema } from '../model/config.js';
import { settlementFaultsSchema } from '../gateway/settlement.js';
import { loadScenario, listScenarios } from '../scenario/loader.js';
import { LiveRun } from '../scenario/live.js';
import { startScenario } from '../scenario/runner.js';
import { generateTraffic } from '../scenario/traffic.js';
import type { Cancel } from '../core/clock.js';
import { chargesOf, groundTruthNdjson, summary, windows } from '../truth/truth.js';
import type { Simulator } from '../simulator.js';

interface Running {
  name: string;
  seed: number;
  startedAtMs: number;
  durationSec: number;
}

/** Control plane: scenarios, live config, reset and ground truth. */
export function simRoutes(
  app: FastifyInstance,
  sim: Simulator,
  scenarioDir: string,
  drive?: { api: string; key: string; pollMs?: number },
): void {
  let running: Running | null = null;
  let live: { run: LiveRun; scenario: string; timeline: unknown[]; end: Cancel } | null = null;

  /** Starting or resetting forgets every charge, so it must wait until the engine is done. */
  const busy = (): boolean => (live !== null && live.run.phase !== 'done') || sim.testsUnderWay();
  const BUSY = errorBody(
    'run_in_progress',
    'Payments of a run or a checkout are still settling; try again in half a minute',
  );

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

  app.get('/sim/scenarios', async () => {
    const scenarios = await listScenarios(scenarioDir);
    const details = await Promise.all(
      scenarios.map(async (name) => {
        const { description, durationSec } = await loadScenario(scenarioDir, name);
        return { name, description, durationSec };
      }),
    );
    return { scenarios, details };
  });

  const driveBody = (): Record<string, unknown> => ({
    phase: live?.run.phase ?? 'idle',
    scenario: live?.scenario ?? null,
    startedAtMs: live === null ? null : (running?.startedAtMs ?? null),
    durationSec: live === null ? null : (running?.durationSec ?? null),
    sent: live?.run.sent ?? 0,
    errors: live?.run.errors ?? 0,
    refunds: live?.run.refunds ?? 0,
    problems: live?.run.problems ?? [],
    timeline: live?.timeline ?? [],
  });

  app.get('/sim/drive', () => driveBody());

  /** Starts a scenario AND sends its payments to the engine, for the dashboard. */
  app.post('/sim/drive/:name/start', async (req, reply) => {
    if (drive === undefined) {
      return reply.code(503).send(errorBody('no_engine', 'DRIVE_API_URL is not set'));
    }
    const name = (req.params as Record<string, string>)['name'] ?? '';
    let scenario;
    try {
      scenario = await loadScenario(scenarioDir, name);
    } catch (err) {
      return reply
        .code(404)
        .send(errorBody('scenario_not_found', `Cannot load scenario "${name}"`, String(err)));
    }
    // Checked after the only await, so two clicks cannot both get past it.
    if (busy()) return reply.code(409).send(BUSY);
    const run = new LiveRun({ ...drive, items: generateTraffic(scenario, scenario.seed) });
    live = {
      run,
      scenario: name,
      timeline: scenario.timeline.map((e) => ({
        atSec: e.atSec,
        gateway: e.gateway,
        change: 'reset' in e ? 'back to normal' : 'changes',
      })),
      end: startScenario(sim, scenario, scenario.seed),
    };
    running = {
      name,
      seed: scenario.seed,
      startedAtMs: sim.clock.nowMs(),
      durationSec: scenario.durationSec,
    };
    run.start().catch((err: unknown) => {
      app.log.error(err);
      run.phase = 'done';
    });
    return reply.code(202).send(driveBody());
  });

  app.post('/sim/drive/stop', () => {
    if (live !== null && live.run.phase === 'sending') {
      live.run.stop();
      live.end();
    }
    return driveBody();
  });

  app.post('/sim/scenarios/:name/start', async (req, reply) => {
    if (busy()) return reply.code(409).send(BUSY);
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

  app.post('/sim/scenarios/:name/stop', (_req, reply) => {
    if (busy()) return reply.code(409).send(BUSY);
    sim.clock.cancelAll();
    running = null;
    return statusBody();
  });

  app.post('/sim/reset', (req, reply) => {
    if (busy()) return reply.code(409).send(BUSY);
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

  app.get('/sim/charges', (req, reply) => {
    const reference = (req.query as Record<string, unknown>)['reference'];
    if (typeof reference !== 'string' || reference === '') {
      return reply.code(400).send(errorBody('invalid_request', 'reference is required'));
    }
    return { charges: chargesOf(sim, reference) };
  });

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
