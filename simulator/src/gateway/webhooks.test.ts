import { describe, expect, it } from 'vitest';
import { cardCharge, CLEAN_CARD, makeSim } from '../testkit.js';
import { sign } from './webhooks.js';

interface Event {
  event_id: string;
  type: string;
  data: { id: string };
}

describe('webhook signing', () => {
  it('matches an independently computed HMAC-SHA256 vector', () => {
    expect(sign('whsec_alpha_dev', '{"a":1}')).toBe(
      'sha256=1ff0b55810757cd2aaacfa6cc9c5bc10e0e5eb67fc9951ee043e314e414f1658',
    );
  });
});

describe('webhook delivery', () => {
  const FIXED = { delay: { p50Ms: 100, p99Ms: 100 }, dropRate: 0, dupRate: 0, reorderWindowMs: 0 };

  it('sends signed events with unique ids to the engine URL', () => {
    const { sim, clock, sink } = makeSim();
    sim.patchConfig('alpha', { ...CLEAN_CARD, webhook: FIXED });
    sim.gateways.alpha.charge('c1', cardCharge('ord-1'));
    clock.runAll();
    expect(sink.received).toHaveLength(1);
    const msg = sink.received[0];
    if (!msg) throw new Error('no webhook');
    expect(msg.url).toBe('http://engine.test/v1/gateways/alpha/webhooks');
    expect(msg.headers['x-signature']).toBe(sign('whsec_alpha_dev', msg.body));
    expect(JSON.parse(msg.body)).toMatchObject({
      type: 'charge.succeeded',
      data: { id: 'c1', status: 'succeeded' },
    });
  });

  it('a ghost success still produces a charge.succeeded webhook (the engine can resolve from it)', () => {
    const { sim, clock, sink } = makeSim();
    sim.patchConfig('alpha', {
      methods: { card: { ghostProb: 1, timeoutProb: 0 } },
      webhook: FIXED,
    });
    expect(sim.gateways.alpha.charge('c1', cardCharge('ord-1')).outcome.kind).toBe('timeout');
    clock.runAll();
    expect(sink.received.map((m) => (JSON.parse(m.body) as Event).type)).toEqual([
      'charge.succeeded',
    ]);
  });

  it('emits refund and void events', () => {
    const { sim, clock, sink } = makeSim();
    sim.patchConfig('alpha', { ...CLEAN_CARD, webhook: FIXED });
    const gw = sim.gateways.alpha;
    gw.charge('c1', cardCharge('ord-1'));
    gw.refund('r1', { charge_id: 'c1', amount_minor: 100 });
    gw.charge('c2', cardCharge('ord-2'));
    gw.void('v1', { charge_id: 'c2' });
    clock.runAll();
    const types = sink.received.map((m) => (JSON.parse(m.body) as Event).type).sort();
    expect(types).toEqual([
      'charge.succeeded',
      'charge.succeeded',
      'refund.succeeded',
      'void.succeeded',
    ]);
  });

  it('drops and duplicates at the configured rates, and records the fate in ground truth', () => {
    const { sim, clock, sink } = makeSim();
    sim.patchConfig('alpha', { ...CLEAN_CARD, webhook: { ...FIXED, dropRate: 0.3, dupRate: 0.2 } });
    const gw = sim.gateways.alpha;
    const n = 3000;
    for (let i = 0; i < n; i++) gw.charge(`c${String(i)}`, cardCharge(`ord-${String(i)}`));
    clock.runAll();

    const truth = [...gw.charges.values()].flatMap((r) => r.webhooks);
    const dropped = truth.filter((w) => w.dropped).length;
    const duplicated = truth.filter((w) => w.duplicated).length;
    expect(dropped / n).toBeGreaterThan(0.27);
    expect(dropped / n).toBeLessThan(0.33);
    expect(duplicated / (n - dropped)).toBeGreaterThan(0.17);
    expect(duplicated / (n - dropped)).toBeLessThan(0.23);
    // What was actually delivered matches the plan exactly.
    expect(sink.received).toHaveLength(n - dropped + duplicated);
    const ids = sink.received.map((m) => (JSON.parse(m.body) as Event).event_id);
    expect(new Set(ids).size).toBe(n - dropped);
    expect(truth.filter((w) => w.dropped).every((w) => w.deliveries.length === 0)).toBe(true);
  });

  it('reorders events when a reorder window is set, and keeps order when it is not', () => {
    const order = (reorderWindowMs: number): string[] => {
      const { sim, clock, sink } = makeSim();
      sim.patchConfig('alpha', { ...CLEAN_CARD, webhook: { ...FIXED, reorderWindowMs } });
      for (let i = 0; i < 50; i++)
        sim.gateways.alpha.charge(`c${String(i).padStart(3, '0')}`, cardCharge(`ord-${String(i)}`));
      clock.runAll();
      return sink.received.map((m) => (JSON.parse(m.body) as Event).data.id);
    };
    const created = Array.from({ length: 50 }, (_, i) => `c${String(i).padStart(3, '0')}`);
    expect(order(0)).toEqual(created);
    expect(order(2000)).not.toEqual(created);
    expect([...order(2000)].sort()).toEqual(created);
  });

  it('does nothing when no sink is configured or the gateway has webhooks disabled', () => {
    const { sim, clock, sink } = makeSim();
    sim.patchConfig('alpha', { ...CLEAN_CARD, webhook: { enabled: false } });
    sim.gateways.alpha.charge('c1', cardCharge('ord-1'));
    clock.runAll();
    expect(sink.received).toHaveLength(0);
  });
});
