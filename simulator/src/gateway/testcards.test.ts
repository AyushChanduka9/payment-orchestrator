import { describe, expect, it } from 'vitest';
import { cardCharge, makeSim } from '../testkit.js';
import type { GatewayName } from '../model/config.js';
import { testCase } from './testcards.js';

function setup() {
  const kit = makeSim();
  const pay = (gateway: GatewayName, instrument: string, reference = 'ord-1') =>
    kit.sim.gateways[gateway].charge(
      `${reference}-${gateway}`,
      cardCharge(reference, 49900, instrument),
    ).outcome;
  const status = (gateway: GatewayName, reference = 'ord-1') =>
    kit.sim.gateways[gateway].getCharge(`${reference}-${gateway}`);
  const told = (): string[] =>
    kit.sink.received.map((r) => (JSON.parse(r.body) as { type: string }).type);
  return { ...kit, pay, status, told };
}

describe('test cards', () => {
  it('are only the documented names, on a card or a UPI handle', () => {
    expect(testCase('test_lost')).toBe('lost');
    expect(testCase('test_lost@arkb')).toBe('lost');
    for (const other of ['411111', 'user1@arkb', 'test_', 'test_other', 'my_test_lost', 'ARKB']) {
      expect(testCase(other), other).toBeNull();
    }
  });

  it('test_ok always succeeds, even at a gateway that fails everything', () => {
    const { sim, pay } = setup();
    sim.patchConfig('alpha', { methods: { card: { successRate: 0, timeoutProb: 0.5 } } });
    for (let i = 0; i < 50; i++) {
      expect(pay('alpha', 'test_ok', `ord-${String(i)}`)).toMatchObject({ http: 201 });
    }
  });

  it('test_declined is declined by every gateway: the customer has no money anywhere', () => {
    const { pay } = setup();
    for (const g of ['alpha', 'beta', 'gamma'] as const) {
      expect(pay(g, 'test_declined')).toMatchObject({
        http: 402,
        body: { code: 'insufficient_funds' },
      });
    }
  });

  it.each(['alpha', 'beta', 'gamma'] as const)(
    'test_down fails at whichever gateway comes first (%s) and works at the next',
    (first) => {
      const { pay, status } = setup();
      const next = first === 'alpha' ? 'beta' : 'alpha';
      expect(pay(first, 'test_down')).toMatchObject({ http: 503 });
      expect(status(first).body).toMatchObject({ status: 'failed' });
      expect(pay(next, 'test_down')).toMatchObject({ http: 201 });
    },
  );

  it('test_lost: no answer, never charged; still lost when the same gateway is asked again', () => {
    const { pay, status, told, clock } = setup();
    expect(pay('alpha', 'test_lost').kind).toBe('timeout');
    expect(status('alpha')).toMatchObject({ http: 404, body: { status: 'not_found' } });
    expect(pay('alpha', 'test_lost').kind).toBe('timeout');
    expect(pay('beta', 'test_lost')).toMatchObject({ http: 201 });
    clock.runUntil(clock.nowMs() + 60_000);
    expect(told()).toEqual(['charge.succeeded']); // beta's
  });

  it('test_ghost: charged, but neither the answer nor a webhook arrives', () => {
    const { pay, status, told, clock } = setup();
    expect(pay('alpha', 'test_ghost').kind).toBe('timeout');
    clock.runUntil(clock.nowMs() + 60_000);
    expect(told()).toEqual([]);
    expect(status('alpha')).toMatchObject({ http: 200, body: { status: 'succeeded' } });
  });

  it('test_double: refuses clearly, then charges after all and reports it', () => {
    const { sim, pay, status, told, clock } = setup();
    expect(pay('alpha', 'test_double')).toMatchObject({ http: 429 });
    expect(status('alpha').body).toMatchObject({ status: 'failed' });
    expect(pay('beta', 'test_double')).toMatchObject({ http: 201 });
    clock.runUntil(clock.nowMs() + 60_000);
    expect(status('alpha').body).toMatchObject({ status: 'succeeded' });
    expect(told()).toEqual(['charge.succeeded', 'charge.succeeded']);
    // It is an ordinary charge from here on, so it can be voided.
    expect(sim.gateways.alpha.void('v1', { charge_id: 'ord-1-alpha' }).http).toBe(201);
  });

  it('two payments do not disturb each other', () => {
    const { pay } = setup();
    expect(pay('alpha', 'test_down', 'a')).toMatchObject({ http: 503 });
    expect(pay('alpha', 'test_down', 'b')).toMatchObject({ http: 503 });
    expect(pay('beta', 'test_down', 'b')).toMatchObject({ http: 201 });
    expect(pay('beta', 'test_down', 'a')).toMatchObject({ http: 201 });
  });

  it('work the same through UPI', () => {
    const { sim } = setup();
    const upi = { ...cardCharge('u1', 100, 'test_down@arkb'), method: 'upi' as const };
    expect(sim.gateways.gamma.charge('k1', upi).outcome).toMatchObject({ http: 503 });
    expect(sim.gateways.alpha.charge('k2', upi).outcome).toMatchObject({ http: 201 });
  });
});
