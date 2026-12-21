import { describe, expect, it } from 'vitest';
import { cardCharge, CLEAN_CARD, makeSim } from '../testkit.js';
import { settlementCsv } from './settlement.js';

describe('settlement CSV', () => {
  it('lists captures (including ghost successes), refunds and voids for the UTC day', () => {
    const { sim } = makeSim();
    const gw = sim.gateways.alpha;
    sim.patchConfig('alpha', CLEAN_CARD);
    gw.charge('c1', cardCharge('ord-1', 10000));
    gw.refund('r1', { charge_id: 'c1', amount_minor: 2500 });
    gw.charge('c2', cardCharge('ord-2', 5000));
    gw.void('v1', { charge_id: 'c2' });
    sim.patchConfig('alpha', { methods: { card: { ghostProb: 1, timeoutProb: 0 } } });
    expect(gw.charge('c3', cardCharge('ord-3', 7000)).outcome.kind).toBe('timeout');

    const lines = settlementCsv(gw.charges.values(), '2026-01-01').trim().split('\n');
    expect(lines[0]).toBe(
      'charge_id,reference,gateway_ref,type,amount_minor,fee_minor,currency,method,status,occurred_at',
    );
    const rows = lines.slice(1).map((l) => l.split(','));
    const find = (id: string, type: string) => rows.find((r) => r[0] === id && r[3] === type);
    expect(find('c1', 'charge')?.slice(4, 6)).toEqual(['10000', '400']);
    expect(find('c1', 'refund')?.[4]).toBe('2500');
    expect(find('c2', 'void')?.[8]).toBe('voided');
    // The ghost success: the client never saw it, but the gateway reports it.
    expect(find('c3', 'charge')?.[4]).toBe('7000');
    expect(rows).toHaveLength(5); // c1 charge + refund, c2 charge + void, c3 ghost charge
  });

  it('is empty (header only) for a day with no activity', () => {
    const { sim } = makeSim();
    expect(settlementCsv(sim.gateways.alpha.charges.values(), '2026-01-02')).toBe(
      'charge_id,reference,gateway_ref,type,amount_minor,fee_minor,currency,method,status,occurred_at\n',
    );
  });
});
