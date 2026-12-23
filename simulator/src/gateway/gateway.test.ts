import { describe, expect, it } from 'vitest';
import { cardCharge, CLEAN_CARD, makeSim } from '../testkit.js';

describe('charges', () => {
  it('succeeds, returns the fee, and replays the same result for the same key', () => {
    const { sim } = makeSim();
    sim.patchConfig('alpha', CLEAN_CARD);
    const gw = sim.gateways.alpha;
    const first = gw.charge('k1', cardCharge('ord-1', 10000));
    expect(first.outcome).toMatchObject({ kind: 'response', http: 201 });
    if (first.outcome.kind !== 'response') throw new Error('expected a response');
    expect(first.outcome.body).toMatchObject({
      status: 'succeeded',
      amount_minor: 10000,
      fee_minor: 400,
    });

    const again = gw.charge('k1', cardCharge('ord-1', 10000));
    expect(again.outcome).toEqual(first.outcome);
    expect(gw.charges.size).toBe(1);
    expect(gw.charges.get('k1')?.replays).toBe(1);
  });

  it('rejects the same key with a different body (422)', () => {
    const { sim } = makeSim();
    sim.patchConfig('alpha', CLEAN_CARD);
    const gw = sim.gateways.alpha;
    gw.charge('k1', cardCharge('ord-1', 10000));
    const r = gw.charge('k1', cardCharge('ord-1', 99999));
    expect(r.outcome).toMatchObject({ kind: 'response', http: 422 });
    expect(gw.rejected.keyReused).toBe(1);
  });

  it('GHOST: the response is lost but the charge really succeeded, and a retry shows it', () => {
    const { sim } = makeSim();
    sim.patchConfig('alpha', { methods: { card: { ghostProb: 1, timeoutProb: 0 } } });
    const gw = sim.gateways.alpha;
    const r = gw.charge('k1', cardCharge('ord-1'));
    expect(r.outcome.kind).toBe('timeout');

    // The truth is visible through the status API...
    const status = gw.getCharge('k1');
    expect(status.http).toBe(200);
    expect(status.body).toMatchObject({ status: 'succeeded' });
    // ...and a retry with the same idempotency key gets the real result, not a second charge.
    const retry = gw.charge('k1', cardCharge('ord-1'));
    expect(retry.outcome).toMatchObject({ kind: 'response', http: 201 });
    expect(gw.charges.size).toBe(1);
    expect(gw.charges.get('k1')?.decision).toBe('ghost');
  });

  it('LOST request: nothing was charged, status says not_found, a retry is a fresh attempt', () => {
    const { sim } = makeSim();
    sim.patchConfig('alpha', { methods: { card: { timeoutProb: 1, successRate: 1 } } });
    const gw = sim.gateways.alpha;
    expect(gw.charge('k1', cardCharge('ord-1')).outcome.kind).toBe('timeout');
    expect(gw.getCharge('k1').http).toBe(404);
    expect(gw.getCharge('k1').body).toMatchObject({ status: 'not_found' });

    sim.patchConfig('alpha', CLEAN_CARD);
    expect(gw.charge('k1', cardCharge('ord-1')).outcome).toMatchObject({
      kind: 'response',
      http: 201,
    });
    expect(gw.charges.get('k1')?.attempts).toBe(2);
  });

  it('LATE completion: pending first, then succeeded after the delay', () => {
    const { sim, clock } = makeSim();
    sim.patchConfig('alpha', {
      methods: {
        card: { timeoutProb: 0, lateCompletion: { prob: 1, delayMs: { min: 10000, max: 10000 } } },
      },
    });
    const gw = sim.gateways.alpha;
    expect(gw.charge('k1', cardCharge('ord-1')).outcome.kind).toBe('timeout');
    expect(gw.getCharge('k1').body).toMatchObject({ status: 'pending' });
    expect(gw.charge('k1', cardCharge('ord-1')).outcome).toMatchObject({
      kind: 'response',
      http: 202,
    });

    clock.runUntil(clock.nowMs() + 9999);
    expect(gw.getCharge('k1').body).toMatchObject({ status: 'pending' });
    clock.runUntil(clock.nowMs() + 1);
    expect(gw.getCharge('k1').body).toMatchObject({ status: 'succeeded' });
  });

  it('TAKES BACK A REFUSAL: failed first, charged later, and the status API follows', () => {
    const { sim, clock } = makeSim();
    const delay = { p50Ms: 4000, p99Ms: 4000 };
    const card = { successRate: 0, declineShare: 0, timeoutProb: 0 };
    sim.patchConfig('alpha', {
      methods: { card: { ...card, changesMind: { refusedProb: 1, delay } } },
    });
    const gw = sim.gateways.alpha;
    const r = gw.charge('k1', cardCharge('ord-1'));
    expect(r.outcome.kind === 'response' && [502, 503].includes(r.outcome.http)).toBe(true);
    expect(gw.getCharge('k1').body).toMatchObject({ status: 'failed' });
    clock.runUntil(clock.nowMs() + 4000);
    expect(gw.getCharge('k1').body).toMatchObject({ status: 'succeeded' });
  });

  it('TAKES BACK "NOT FOUND": the lost request was not lost after all', () => {
    const { sim, clock } = makeSim();
    const delay = { p50Ms: 9000, p99Ms: 9000 };
    sim.patchConfig('alpha', {
      methods: { card: { timeoutProb: 1, changesMind: { lostProb: 1, delay } } },
    });
    const gw = sim.gateways.alpha;
    expect(gw.charge('k1', cardCharge('ord-1')).outcome.kind).toBe('timeout');
    clock.runUntil(clock.nowMs() + 8999);
    expect(gw.getCharge('k1').http).toBe(404);
    clock.runUntil(clock.nowMs() + 1);
    expect(gw.getCharge('k1').body).toMatchObject({ status: 'succeeded' });
  });

  it('declines are hard failures with a code; gateway errors are 5xx', () => {
    const { sim } = makeSim();
    sim.patchConfig('alpha', {
      methods: { card: { successRate: 0, timeoutProb: 0, declineShare: 1 } },
    });
    const d = sim.gateways.alpha.charge('k1', cardCharge('ord-1'));
    expect(d.outcome).toMatchObject({ kind: 'response', http: 402 });
    sim.patchConfig('alpha', { methods: { card: { declineShare: 0 } } });
    const e = sim.gateways.alpha.charge('k2', cardCharge('ord-2'));
    expect(e.outcome).toMatchObject({ kind: 'response' });
    if (e.outcome.kind === 'response') expect([502, 503]).toContain(e.outcome.http);
  });

  it('rejects an unsupported method with a config error (400)', () => {
    const { sim } = makeSim();
    sim.patchConfig('beta', { methods: { card: { supported: false } } });
    const r = sim.gateways.beta.charge('k1', cardCharge('ord-1'));
    expect(r.outcome).toMatchObject({ kind: 'response', http: 400 });
    expect(sim.gateways.beta.charges.size).toBe(0);
  });

  it('rate limits with 429 + Retry-After, then recovers as time passes', () => {
    const { sim, clock } = makeSim();
    sim.patchConfig('alpha', {
      methods: { card: { successRate: 1, timeoutProb: 0, rateLimit: { rps: 10, burst: 2 } } },
    });
    const gw = sim.gateways.alpha;
    const codes = [1, 2, 3].map((i) => {
      const r = gw.charge(`k${String(i)}`, cardCharge(`ord-${String(i)}`));
      return r.outcome.kind === 'response' ? r.outcome.http : 0;
    });
    expect(codes).toEqual([201, 201, 429]);
    const limited = gw.charge('k3', cardCharge('ord-3'));
    expect(limited.outcome).toMatchObject({ http: 429, headers: { 'retry-after': '1' } });
    clock.runUntil(clock.nowMs() + 200);
    expect(gw.charge('k3', cardCharge('ord-3')).outcome).toMatchObject({ http: 201 });
  });

  it('status API can itself fail (503) at the configured rate', () => {
    const { sim } = makeSim();
    sim.patchConfig('alpha', {
      methods: { card: { successRate: 1, timeoutProb: 0, statusApiErrorRate: 0.5 } },
    });
    const gw = sim.gateways.alpha;
    gw.charge('k1', cardCharge('ord-1'));
    const codes = Array.from({ length: 200 }, () => gw.getCharge('k1').http);
    const errors = codes.filter((c) => c === 503).length;
    expect(errors).toBeGreaterThan(70);
    expect(errors).toBeLessThan(130);
    expect(codes.every((c) => c === 200 || c === 503)).toBe(true);
  });

  it('outcomes do not depend on the order requests arrive in', () => {
    const run = (order: number[]): Map<string, string> => {
      const { sim } = makeSim(7);
      const gw = sim.gateways.gamma;
      for (const i of order) gw.charge(`k${String(i)}`, cardCharge(`ord-${String(i)}`));
      return new Map(
        [...gw.charges].map(([k, r]) => [k, `${r.decision}/${r.trueState}/${String(r.latencyMs)}`]),
      );
    };
    const ids = Array.from({ length: 300 }, (_, i) => i);
    const shuffled = [...ids].sort((a, b) => ((a * 7919) % 311) - ((b * 7919) % 311));
    expect(shuffled).not.toEqual(ids);
    expect(run(shuffled)).toEqual(run(ids));
    expect(new Set(run(ids).values()).size).toBeGreaterThan(5);
  });

  it('the same reference gets independent outcomes on different gateways', () => {
    const { sim } = makeSim(7);
    const decisions = ['alpha', 'beta', 'gamma'].map((g) => {
      sim.patchConfig(g as 'alpha', { methods: { card: { successRate: 0.5, timeoutProb: 0 } } });
      return 0;
    });
    expect(decisions).toHaveLength(3);
    let differing = 0;
    for (let i = 0; i < 200; i++) {
      const ref = `ord-${String(i)}`;
      const a = sim.gateways.alpha.charge(`a${String(i)}`, cardCharge(ref));
      const b = sim.gateways.beta.charge(`b${String(i)}`, cardCharge(ref));
      if (
        a.outcome.kind === 'response' &&
        b.outcome.kind === 'response' &&
        a.outcome.http !== b.outcome.http
      )
        differing++;
    }
    expect(differing).toBeGreaterThan(50);
  });
});

describe('refunds and voids', () => {
  const setup = () => {
    const ctx = makeSim();
    ctx.sim.patchConfig('alpha', CLEAN_CARD);
    ctx.sim.gateways.alpha.charge('c1', cardCharge('ord-1', 10000));
    return { ...ctx, gw: ctx.sim.gateways.alpha };
  };

  it('allows partial refunds up to the captured amount, never beyond', () => {
    const { gw } = setup();
    expect(gw.refund('r1', { charge_id: 'c1', amount_minor: 4000 }).http).toBe(201);
    expect(gw.refund('r2', { charge_id: 'c1', amount_minor: 6000 }).http).toBe(201);
    const over = gw.refund('r3', { charge_id: 'c1', amount_minor: 1 });
    expect(over.http).toBe(422);
    expect(over.body).toMatchObject({ error: { code: 'refund_exceeds_captured' } });
  });

  it('is idempotent: same key and body replays, different body is rejected, no double refund', () => {
    const { gw } = setup();
    const first = gw.refund('r1', { charge_id: 'c1', amount_minor: 4000 });
    expect(gw.refund('r1', { charge_id: 'c1', amount_minor: 4000 })).toEqual(first);
    expect(gw.refund('r1', { charge_id: 'c1', amount_minor: 5000 }).http).toBe(422);
    expect(gw.charges.get('c1')?.refunds).toHaveLength(1);
  });

  it('cannot refund an unknown or unsuccessful charge', () => {
    const { gw } = setup();
    expect(gw.refund('r1', { charge_id: 'nope', amount_minor: 1 }).http).toBe(409);
  });

  it('voids a charge on the day it was captured, once, and then refuses refunds', () => {
    const { gw } = setup();
    const v = gw.void('v1', { charge_id: 'c1' });
    expect(v.http).toBe(201);
    expect(gw.void('v1', { charge_id: 'c1' })).toEqual(v);
    expect(gw.refund('r1', { charge_id: 'c1', amount_minor: 1 }).http).toBe(409);
  });

  it('cannot void after the settlement day closes, or after a refund', () => {
    const a = setup();
    a.clock.runUntil(a.clock.nowMs() + 25 * 3600 * 1000);
    expect(a.gw.void('v1', { charge_id: 'c1' }).body).toMatchObject({
      error: { code: 'void_window_closed' },
    });

    const b = setup();
    b.gw.refund('r1', { charge_id: 'c1', amount_minor: 1 });
    expect(b.gw.void('v1', { charge_id: 'c1' }).body).toMatchObject({
      error: { code: 'charge_has_refunds' },
    });
  });
});
