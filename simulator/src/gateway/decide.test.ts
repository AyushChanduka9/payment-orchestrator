import { describe, expect, it } from 'vitest';
import { defaultGatewayConfig, applyConfigPatch } from '../model/config.js';
import { decide, type DecideInput } from './decide.js';

const base = defaultGatewayConfig('alpha');

function input(cfgPatch: unknown, reference: string): DecideInput {
  const cfg = applyConfigPatch(base, { methods: { card: cfgPatch } }).methods.card;
  return { seed: 1, gateway: 'alpha', reference, attempt: 0, method: 'card', bank: 'nimbus', cfg };
}

function fractions(cfgPatch: unknown, n: number): Record<string, number> {
  const counts: Record<string, number> = {};
  for (let i = 0; i < n; i++) {
    const d = decide(input(cfgPatch, `ref-${String(i)}`));
    counts[d.decision] = (counts[d.decision] ?? 0) + 1;
  }
  return Object.fromEntries(Object.entries(counts).map(([k, v]) => [k, v / n]));
}

describe('decide', () => {
  it('is a pure function of its inputs', () => {
    const a = decide(input({}, 'ord-1'));
    decide(input({}, 'ord-2'));
    expect(decide(input({}, 'ord-1'))).toEqual(a);
  });

  it('observed success rate matches the configured one', () => {
    const f = fractions({ successRate: 0.9, timeoutProb: 0 }, 20000);
    expect(f['succeeded']).toBeGreaterThan(0.885);
    expect(f['succeeded']).toBeLessThan(0.915);
  });

  it('splits failures into declines and gateway errors by declineShare', () => {
    const f = fractions({ successRate: 0, timeoutProb: 0, declineShare: 0.25 }, 20000);
    expect(f['declined']).toBeGreaterThan(0.235);
    expect(f['declined']).toBeLessThan(0.265);
    expect(f['error']).toBeGreaterThan(0.735);
    expect(f['error']).toBeLessThan(0.765);
  });

  it('ghost, late and lost bands match their probabilities and never overlap', () => {
    const f = fractions(
      { successRate: 1, ghostProb: 0.1, timeoutProb: 0.05, lateCompletion: { prob: 0.05 } },
      40000,
    );
    expect(f['ghost']).toBeGreaterThan(0.09);
    expect(f['ghost']).toBeLessThan(0.11);
    expect(f['late']).toBeGreaterThan(0.04);
    expect(f['late']).toBeLessThan(0.06);
    expect(f['lost']).toBeGreaterThan(0.04);
    expect(f['lost']).toBeLessThan(0.06);
    const total = Object.values(f).reduce((a, b) => a + b, 0);
    expect(total).toBeCloseTo(1, 9);
  });

  it('a bank outage always fails, whatever the success rate', () => {
    const cfg = applyConfigPatch(base, {
      methods: { upi: { successRate: 1, outageBanks: ['ARKB'] } },
    }).methods.upi;
    for (let i = 0; i < 200; i++) {
      const d = decide({
        seed: 1,
        gateway: 'alpha',
        reference: `r${String(i)}`,
        attempt: 0,
        method: 'upi',
        bank: 'ARKB',
        cfg,
      });
      expect(d.decision).toBe('bank_outage');
    }
    const other = decide({
      seed: 1,
      gateway: 'alpha',
      reference: 'x',
      attempt: 0,
      method: 'upi',
      bank: 'BRLN',
      cfg,
    });
    expect(other.decision).not.toBe('bank_outage');
  });

  it('a retry of a lost request is a fresh draw', () => {
    const cfg = applyConfigPatch(base, { methods: { card: { timeoutProb: 0.5, successRate: 1 } } })
      .methods.card;
    const kinds = new Set<string>();
    for (let attempt = 0; attempt < 30; attempt++) {
      kinds.add(
        decide({
          seed: 1,
          gateway: 'alpha',
          reference: 'same',
          attempt,
          method: 'card',
          bank: 'nimbus',
          cfg,
        }).decision,
      );
    }
    expect(kinds.has('lost') && kinds.has('succeeded')).toBe(true);
  });

  it('a gateway can take back a refusal or a lost request, at the configured rates', () => {
    const f = fractions(
      {
        successRate: 0,
        declineShare: 0,
        timeoutProb: 0.5,
        changesMind: { refusedProb: 0.2, lostProb: 0.1 },
      },
      20000,
    );
    expect(f['refused_then_charged']).toBeCloseTo(0.1, 1.5);
    expect(f['error']).toBeCloseTo(0.4, 1.5);
    expect(f['lost_then_charged']).toBeCloseTo(0.05, 1.5);
    expect(f['lost']).toBeCloseTo(0.45, 1.5);
  });

  it('taking back a "no" changes nothing about the other decisions', () => {
    const patch = { successRate: 0.5, timeoutProb: 0.2, ghostProb: 0.1 };
    const undo: Record<string, string> = {
      refused_then_charged: 'error',
      lost_then_charged: 'lost',
    };
    for (let i = 0; i < 2000; i++) {
      const ref = `ref-${String(i)}`;
      const { lateDelayMs, decision, ...rest } = decide(
        input({ ...patch, changesMind: { refusedProb: 1, lostProb: 1 } }, ref),
      );
      expect({ decision: undo[decision] ?? decision, ...rest }).toEqual(decide(input(patch, ref)));
      expect(lateDelayMs !== undefined).toBe(decision in undo);
    }
  });
});
