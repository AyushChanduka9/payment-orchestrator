import path from 'node:path';
import Fastify, { type FastifyInstance } from 'fastify';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { buildServer } from '../server.js';

const DIR = path.resolve(import.meta.dirname, '../../../bench/scenarios');

interface Status {
  phase: string;
  scenario: string | null;
  sent: number;
  errors: number;
  timeline: { atSec: number; gateway: string; change: string }[];
}

/** The simulator with traffic pointed at a stand-in engine whose payments settle on command. */
describe('driving a scenario from the dashboard', () => {
  let engine: FastifyInstance;
  let app: FastifyInstance;
  let settled = false;
  let received = 0;

  beforeEach(async () => {
    settled = false;
    received = 0;
    engine = Fastify();
    engine.post('/v1/payments', (_req, reply) => {
      received++;
      return reply
        .code(201)
        .send({ id: `p${String(received)}`, state: 'resolving', attempts: [{ gateway: 'alpha' }] });
    });
    engine.get('/v1/payments/:id', (req) => ({
      id: (req.params as { id: string }).id,
      state: settled ? 'captured' : 'resolving',
      attempts: [{ gateway: 'alpha' }],
    }));
    const api = await engine.listen({ port: 0, host: '127.0.0.1' });
    app = buildServer({
      scenarioDir: DIR,
      logger: false,
      drive: { api, key: 'k', pollMs: 20 },
    });
  });

  afterEach(async () => {
    settled = true;
    await app.inject({ method: 'POST', url: '/sim/drive/stop' });
    await app.close();
    await engine.close();
  });

  const status = async (): Promise<Status> =>
    (await app.inject({ method: 'GET', url: '/sim/drive' })).json<Status>();
  const start = async (name: string): Promise<number> =>
    (await app.inject({ method: 'POST', url: `/sim/drive/${name}/start` })).statusCode;

  it('starts the scenario and its traffic together', async () => {
    expect((await status()).phase).toBe('idle');
    expect(await start('live-demo')).toBe(202);
    await vi.waitFor(() => {
      expect(received).toBeGreaterThan(3);
    }, 3000);
    const s = await status();
    expect(s).toMatchObject({ phase: 'sending', scenario: 'live-demo', errors: 0 });
    expect(s.timeline).toEqual([
      { atSec: 45, gateway: 'alpha', change: 'changes' },
      { atSec: 100, gateway: 'alpha', change: 'back to normal' },
    ]);
  });

  it('refuses a second run until every payment of the first has settled', async () => {
    expect(await start('live-demo')).toBe(202);
    await vi.waitFor(() => {
      expect(received).toBeGreaterThan(0);
    }, 3000);
    expect(await start('steady')).toBe(409);
    await app.inject({ method: 'POST', url: '/sim/drive/stop' });
    await vi.waitFor(async () => {
      expect((await status()).phase).toBe('settling');
    });
    expect(await start('steady')).toBe(409); // the simulator must not forget those charges yet
    // The other door to the same reset is locked too.
    const direct = await app.inject({ method: 'POST', url: '/sim/scenarios/steady/start' });
    expect(direct.statusCode).toBe(409);
    settled = true;
    await vi.waitFor(async () => {
      expect((await status()).phase).toBe('done');
    });
    expect(await start('steady')).toBe(202);
  });

  it('stopping sends nothing more and puts the gateways back to normal', async () => {
    await start('live-demo');
    await app.inject({
      method: 'PUT',
      url: '/sim/gateways/alpha/config',
      payload: { methods: { card: { successRate: 0.1 } } },
    });
    await app.inject({ method: 'POST', url: '/sim/drive/stop' });
    const config = (await app.inject({ method: 'GET', url: '/sim/gateways/alpha/config' })).json<{
      methods: { card: { successRate: number } };
    }>();
    expect(config.methods.card.successRate).toBeGreaterThan(0.9);
    await vi.waitFor(async () => {
      expect((await status()).phase).not.toBe('sending');
    });
    const before = received;
    await new Promise((r) => setTimeout(r, 300));
    expect(received).toBe(before);
  });

  it('answers clearly for unknown scenarios and when no engine is configured', async () => {
    expect(await start('nope')).toBe(404);
    const alone = buildServer({ scenarioDir: DIR, logger: false });
    const res = await alone.inject({ method: 'POST', url: '/sim/drive/steady/start' });
    expect(res.statusCode).toBe(503);
    await alone.close();
  });
});
