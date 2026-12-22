import path from 'node:path';
import { afterEach, describe, expect, it } from 'vitest';
import type { FastifyInstance } from 'fastify';
import { RealClock } from '../core/clock.js';
import { CaptureSink } from '../gateway/webhooks.js';
import { DEV_SECRETS } from '../scenario/runner.js';
import { buildServer } from '../server.js';
import { Simulator } from '../simulator.js';

const DIR = path.resolve(import.meta.dirname, '../../../bench/scenarios');
const CLEAN = {
  methods: { card: { successRate: 1, timeoutProb: 0, latency: { p50Ms: 1, p99Ms: 2 } } },
};
const charge = {
  amount_minor: 10000,
  currency: 'INR',
  method: 'card',
  instrument: '411111',
  reference: 'ord-1',
};

function setup(): { app: FastifyInstance; sim: Simulator } {
  const sim = new Simulator({
    seed: 1,
    clock: new RealClock(),
    sink: new CaptureSink(),
    webhookBaseUrl: 'http://engine.test/v1/gateways',
    webhookSecrets: DEV_SECRETS,
  });
  sim.patchConfig('alpha', CLEAN);
  return { app: buildServer({ sim, scenarioDir: DIR, logger: false }), sim };
}

let toClose: FastifyInstance | undefined;
afterEach(async () => {
  await toClose?.close();
  toClose = undefined;
});

describe('gateway HTTP API', () => {
  it('creates a charge, replays it, and exposes its true status', async () => {
    const { app } = setup();
    toClose = app;
    const headers = { 'idempotency-key': 'k1' };
    const first = await app.inject({
      method: 'POST',
      url: '/gateways/alpha/charges',
      headers,
      payload: charge,
    });
    expect(first.statusCode).toBe(201);
    expect(first.json()).toMatchObject({ status: 'succeeded', fee_minor: 400 });
    const replay = await app.inject({
      method: 'POST',
      url: '/gateways/alpha/charges',
      headers,
      payload: charge,
    });
    expect(replay.json()).toEqual(first.json());
    const status = await app.inject({ method: 'GET', url: '/gateways/alpha/charges/k1' });
    expect(status.statusCode).toBe(200);
    expect(status.json()).toMatchObject({ status: 'succeeded' });
    expect(
      (await app.inject({ method: 'GET', url: '/gateways/alpha/charges/nope' })).statusCode,
    ).toBe(404);
  });

  it('validates input with the engine-style error format', async () => {
    const { app } = setup();
    toClose = app;
    const noKey = await app.inject({
      method: 'POST',
      url: '/gateways/alpha/charges',
      payload: charge,
    });
    expect(noKey.statusCode).toBe(400);
    expect(noKey.json()).toMatchObject({ error: { code: 'invalid_request' } });
    const bad = await app.inject({
      method: 'POST',
      url: '/gateways/alpha/charges',
      headers: { 'idempotency-key': 'k' },
      payload: { ...charge, amount_minor: -5, surprise: true },
    });
    expect(bad.statusCode).toBe(400);
    expect(
      (
        await app.inject({
          method: 'POST',
          url: '/gateways/zeta/charges',
          headers: { 'idempotency-key': 'k' },
          payload: charge,
        })
      ).statusCode,
    ).toBe(404);
  });

  it('refunds, voids and serves a settlement CSV', async () => {
    const { app } = setup();
    toClose = app;
    await app.inject({
      method: 'POST',
      url: '/gateways/alpha/charges',
      headers: { 'idempotency-key': 'k1' },
      payload: charge,
    });
    const refund = await app.inject({
      method: 'POST',
      url: '/gateways/alpha/refunds',
      headers: { 'idempotency-key': 'r1' },
      payload: { charge_id: 'k1', amount_minor: 100 },
    });
    expect(refund.statusCode).toBe(201);
    const over = await app.inject({
      method: 'POST',
      url: '/gateways/alpha/refunds',
      headers: { 'idempotency-key': 'r2' },
      payload: { charge_id: 'k1', amount_minor: 99999 },
    });
    expect(over.statusCode).toBe(422);
    const today = new Date().toISOString().slice(0, 10);
    const csv = await app.inject({
      method: 'GET',
      url: `/gateways/alpha/settlements?date=${today}`,
    });
    expect(csv.headers['content-type']).toContain('text/csv');
    expect(csv.body.split('\n')[0]).toContain('charge_id,reversal_id,reference');
    expect(csv.body).toContain(',charge,');
    expect(
      (await app.inject({ method: 'GET', url: '/gateways/alpha/settlements?date=yesterday' }))
        .statusCode,
    ).toBe(400);
  });

  it('a lost response really drops the connection (reset mode)', async () => {
    const { app, sim } = setup();
    toClose = app;
    sim.patchConfig('alpha', { methods: { card: { timeoutProb: 1 } }, timeoutMode: 'reset' });
    await app.listen({ port: 0, host: '127.0.0.1' });
    const addr = app.server.address();
    const port = typeof addr === 'object' && addr ? addr.port : 0;
    await expect(
      fetch(`http://127.0.0.1:${String(port)}/gateways/alpha/charges`, {
        method: 'POST',
        headers: { 'idempotency-key': 'k9', 'content-type': 'application/json' },
        body: JSON.stringify(charge),
      }),
    ).rejects.toThrow();
  });

  it('hold-then-drop mode waits before dropping', async () => {
    const { app, sim } = setup();
    toClose = app;
    sim.patchConfig('alpha', {
      methods: { card: { timeoutProb: 1 } },
      timeoutMode: 'hang',
      timeoutHangMs: 150,
    });
    await app.listen({ port: 0, host: '127.0.0.1' });
    const addr = app.server.address();
    const port = typeof addr === 'object' && addr ? addr.port : 0;
    const started = Date.now();
    await expect(
      fetch(`http://127.0.0.1:${String(port)}/gateways/alpha/charges`, {
        method: 'POST',
        headers: { 'idempotency-key': 'k9', 'content-type': 'application/json' },
        body: JSON.stringify(charge),
      }),
    ).rejects.toThrow();
    expect(Date.now() - started).toBeGreaterThanOrEqual(140);
  });
});

describe('control API', () => {
  it('lists and starts scenarios, applies the timeline, and exposes ground truth', async () => {
    const { app } = setup();
    toClose = app;
    const list = await app.inject({ method: 'GET', url: '/sim/scenarios' });
    expect(list.json<{ scenarios: string[] }>().scenarios).toContain('degradation');
    expect(
      (await app.inject({ method: 'POST', url: '/sim/scenarios/nope/start' })).statusCode,
    ).toBe(404);
    expect(
      (await app.inject({ method: 'POST', url: '/sim/scenarios/steady/start?seed=abc' }))
        .statusCode,
    ).toBe(400);

    const start = await app.inject({
      method: 'POST',
      url: '/sim/scenarios/degradation/start?seed=9',
    });
    expect(start.statusCode).toBe(202);
    expect(start.json()).toMatchObject({
      seed: 9,
      active: true,
      scenario: { name: 'degradation' },
    });

    await app.inject({ method: 'PUT', url: '/sim/gateways/alpha/config', payload: CLEAN });
    await app.inject({
      method: 'POST',
      url: '/gateways/alpha/charges',
      headers: { 'idempotency-key': 'k1' },
      payload: charge,
    });
    const truth = await app.inject({ method: 'GET', url: '/sim/ground-truth' });
    expect(truth.headers['content-type']).toContain('ndjson');
    expect(JSON.parse(truth.body.trim())).toMatchObject({
      key: 'k1',
      trueState: 'succeeded',
      gateway: 'alpha',
    });
    const sum = await app.inject({ method: 'GET', url: '/sim/ground-truth/summary' });
    expect(sum.json()).toMatchObject({ seed: 9, records: 1 });
    expect(sum.json<{ hash: string }>().hash).toMatch(/^[0-9a-f]{64}$/);

    const stop = await app.inject({ method: 'POST', url: '/sim/scenarios/degradation/stop' });
    expect(stop.json()).toMatchObject({ scenario: null });
    const reset = await app.inject({ method: 'POST', url: '/sim/reset?seed=3' });
    expect(reset.json()).toMatchObject({ seed: 3 });
    expect(
      (await app.inject({ method: 'GET', url: '/sim/ground-truth/summary' })).json<{
        records: number;
      }>().records,
    ).toBe(0);
  });

  it('rejects invalid live config patches and unknown gateways', async () => {
    const { app } = setup();
    toClose = app;
    const bad = await app.inject({
      method: 'PUT',
      url: '/sim/gateways/alpha/config',
      payload: { methods: { card: { successRate: 5 } } },
    });
    expect(bad.statusCode).toBe(400);
    expect(bad.json()).toMatchObject({ error: { code: 'invalid_config' } });
    expect(
      (
        await app.inject({
          method: 'PUT',
          url: '/sim/gateways/alpha/config',
          payload: { bogus: 1 },
        })
      ).statusCode,
    ).toBe(400);
    expect(
      (await app.inject({ method: 'PUT', url: '/sim/gateways/zeta/config', payload: {} }))
        .statusCode,
    ).toBe(404);
    const ok = await app.inject({
      method: 'PUT',
      url: '/sim/gateways/beta/config',
      payload: { methods: { upi: { outageBanks: ['ARKB'] } } },
    });
    expect(ok.json()).toMatchObject({ methods: { upi: { outageBanks: ['ARKB'] } } });
  });
});

describe('test payments over HTTP', () => {
  const pay = (app: FastifyInstance, gateway: string, instrument: string) =>
    app.inject({
      method: 'POST',
      url: `/gateways/${gateway}/charges`,
      headers: { 'idempotency-key': `key-${gateway}` },
      payload: { ...charge, instrument, reference: 'shop-1' },
    });

  it('shows what really happened to one payment, first gateway first', async () => {
    const { app } = setup();
    toClose = app;
    expect((await pay(app, 'beta', 'test_down')).statusCode).toBe(503);
    expect((await pay(app, 'alpha', 'test_down')).statusCode).toBe(201);
    const res = await app.inject({ method: 'GET', url: '/sim/charges?reference=shop-1' });
    expect(res.json()).toMatchObject({
      charges: [
        { gateway: 'beta', told: 'error', truth: 'failed', kept_minor: 0 },
        { gateway: 'alpha', told: 'succeeded', truth: 'succeeded', kept_minor: 10000 },
      ],
    });
    const other = await app.inject({ method: 'GET', url: '/sim/charges?reference=other' });
    expect(other.json()).toEqual({ charges: [] });
    expect((await app.inject({ method: 'GET', url: '/sim/charges' })).statusCode).toBe(400);
  });

  it('counts a voided charge as given back', async () => {
    const { app, sim } = setup();
    toClose = app;
    await pay(app, 'alpha', 'test_ok');
    sim.gateways.alpha.void('v1', { charge_id: 'key-alpha' });
    const res = await app.inject({ method: 'GET', url: '/sim/charges?reference=shop-1' });
    expect(res.json()).toMatchObject({ charges: [{ truth: 'succeeded', kept_minor: 0 }] });
  });

  it('refuses to forget the charges while a test payment may still be settling', async () => {
    const { app } = setup();
    toClose = app;
    const reset = async (): Promise<number> =>
      (await app.inject({ method: 'POST', url: '/sim/reset' })).statusCode;
    await pay(app, 'alpha', '411111');
    expect(await reset()).toBe(200);
    await pay(app, 'alpha', 'test_ok');
    expect(await reset()).toBe(409);
    const start = await app.inject({ method: 'POST', url: '/sim/scenarios/steady/start' });
    expect(start.statusCode).toBe(409);
  });
});
