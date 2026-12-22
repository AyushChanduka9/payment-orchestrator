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

    const lines = settlementCsv(gw.settlement('2026-01-01').rows).trim().split('\n');
    expect(lines[0]).toBe(
      'charge_id,reversal_id,reference,gateway_ref,type,amount_minor,fee_minor,currency,method,status,occurred_at',
    );
    const rows = lines.slice(1).map((l) => l.split(','));
    const find = (id: string, type: string) => rows.find((r) => r[0] === id && r[4] === type);
    expect(find('c1', 'charge')?.slice(5, 7)).toEqual(['10000', '400']);
    expect(find('c1', 'refund')?.[5]).toBe('2500');
    expect(find('c2', 'void')?.[9]).toBe('voided');
    // Refunds and voids carry the client's own key.
    expect(find('c1', 'refund')?.[1]).toBe('r1');
    expect(find('c2', 'void')?.[1]).toBe('v1');
    // The ghost success: the client never saw it, but the gateway reports it.
    expect(find('c3', 'charge')?.[5]).toBe('7000');
    expect(rows).toHaveLength(5); // c1 charge + refund, c2 charge + void, c3 ghost charge
  });

  it('is empty (header only) for a day with no activity', () => {
    const { sim } = makeSim();
    expect(settlementCsv(sim.gateways.alpha.settlement('2026-01-02').rows)).toBe(
      'charge_id,reversal_id,reference,gateway_ref,type,amount_minor,fee_minor,currency,method,status,occurred_at\n',
    );
  });

  it('injects each fault into a different charge, repeatably, and leaves the truth alone', () => {
    const { sim } = makeSim();
    const gw = sim.gateways.alpha;
    sim.patchConfig('alpha', CLEAN_CARD);
    for (let i = 0; i < 8; i++) gw.charge(`c${String(i)}`, cardCharge(`o-${String(i)}`, 10000));
    gw.refund('r0', { charge_id: 'c0', amount_minor: 1 });
    const truth = JSON.stringify([...gw.charges.values()]);
    const honest = gw.settlement('2026-01-01').rows;
    gw.settlementFaults = {
      dropCharges: 1,
      alterAmounts: 1,
      alterFees: 1,
      failCharges: 1,
      phantomCharges: 1,
    };
    const { rows, injected } = gw.settlement('2026-01-01');
    expect(gw.settlement('2026-01-01')).toEqual({ rows, injected });
    expect(JSON.stringify([...gw.charges.values()])).toBe(truth);

    const id = (f: string) => injected.find((x) => x.fault === f)?.charge_id;
    expect(new Set(injected.map((x) => x.charge_id)).size).toBe(5);
    expect(injected.map((x) => x.charge_id)).not.toContain('c0'); // has a refund
    const lie = (f: string) => rows.find((r) => r.charge_id === id(f));
    expect(lie('dropCharges')).toBeUndefined();
    expect(lie('alterAmounts')?.amount_minor).toBe(10100);
    expect(lie('alterFees')?.fee_minor).toBe((honest[0]?.fee_minor ?? 0) + 1);
    expect(lie('failCharges')?.status).toBe('failed');
    expect(lie('phantomCharges')?.charge_id).toBe('phantom-1');
    expect(rows).toHaveLength(honest.length); // one dropped, one invented
  });
});
