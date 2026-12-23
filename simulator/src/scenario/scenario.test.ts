import { readdirSync } from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import { loadScenario, listScenarios } from './loader.js';
import { runVirtual, SIM_EPOCH_MS } from './runner.js';
import { parseScenario, scenarioSchema } from './schema.js';
import { generateTraffic } from './traffic.js';
import { groundTruthNdjson } from '../truth/truth.js';

const DIR = path.resolve(import.meta.dirname, '../../../bench/scenarios');
const SIX = ['bank-outage', 'cost-tradeoff', 'degradation', 'flapping', 'ghost-storm', 'steady'];

async function load(name: string) {
  return loadScenario(DIR, name);
}

describe('scenario files', () => {
  it('ships the six scenarios from the spec, plus the ones for demos and for changed answers', async () => {
    expect(await listScenarios(DIR)).toEqual([...SIX, 'change-of-mind', 'live-demo'].sort());
    expect(readdirSync(DIR).filter((f) => f.endsWith('.json'))).toHaveLength(8);
  });

  it.each([...SIX, 'change-of-mind', 'live-demo'])(
    '%s validates (schema and every config patch)',
    async (name) => {
      const s = await load(name);
      expect(s.name).toBe(name);
      expect(s.description.length).toBeGreaterThan(10);
    },
  );

  it('rejects malformed scenarios', async () => {
    const good = await load('steady');
    expect(() => scenarioSchema.parse({ ...good, extra: 1 })).toThrow();
    expect(() =>
      parseScenario({
        ...good,
        timeline: [
          { atSec: 5, gateway: 'alpha', patch: { methods: { card: { successRate: 2 } } } },
        ],
      }),
    ).toThrow();
    expect(() =>
      parseScenario({
        ...good,
        timeline: [{ atSec: 5, gateway: 'alpha', patch: { nonsense: true } }],
      }),
    ).toThrow();
    expect(() =>
      parseScenario({ ...good, timeline: [{ atSec: 99999, gateway: 'alpha', reset: true }] }),
    ).toThrow();
    expect(() => parseScenario({ ...good, durationSec: 0 })).toThrow();
  });

  it('refuses names that could escape the scenario directory', async () => {
    await expect(loadScenario(DIR, '../package')).rejects.toThrow('invalid scenario name');
    await expect(loadScenario(DIR, 'nope')).rejects.toThrow();
  });
});

describe('traffic generator', () => {
  it('is deterministic for a seed, different for another, and honours the rate', async () => {
    const s = await load('steady');
    const a = generateTraffic(s, 1);
    expect(generateTraffic(s, 1)).toEqual(a);
    expect(generateTraffic(s, 2)).not.toEqual(a);
    const expected = 20 * s.durationSec;
    expect(a.length).toBeGreaterThan(expected * 0.93);
    expect(a.length).toBeLessThan(expected * 1.07);
    expect(a.every((i, idx) => idx === 0 || i.atMs >= (a[idx - 1]?.atMs ?? 0))).toBe(true);
    expect(new Set(a.map((i) => i.reference)).size).toBe(a.length);
  });
});

describe('PHASE 2 EXIT CHECK: a seeded scenario produces identical results on two runs', () => {
  it('degradation, seed 42: identical ground truth and hash; another seed differs', async () => {
    const s = await load('degradation');
    const one = runVirtual(s, 42);
    const two = runVirtual(s, 42);
    expect(two.hash).toBe(one.hash);
    expect(groundTruthNdjson(two.sim)).toBe(groundTruthNdjson(one.sim));
    expect(two.summary).toEqual(one.summary);
    expect(runVirtual(s, 43).hash).not.toBe(one.hash);
  }, 60000);

  it.each(SIX)(
    '%s is reproducible',
    async (name) => {
      const s = await load(name);
      expect(runVirtual(s, 5).hash).toBe(runVirtual(s, 5).hash);
    },
    60000,
  );
});

describe('scenario behaviour', () => {
  const rate = (w: { successRate: number | null }[], from: number, to: number): number => {
    const part = w.slice(from, to);
    return part.reduce((s, x) => s + (x.successRate ?? 0), 0) / part.length;
  };

  it('degradation: alpha collapses between 200s and 400s, then recovers; others unaffected', async () => {
    const run = runVirtual(await load('degradation'), 42, 100);
    const alpha = run.windows.alpha;
    expect(rate(alpha, 0, 2)).toBeGreaterThan(0.9);
    expect(rate(alpha, 2, 4)).toBeLessThan(0.5);
    expect(rate(alpha, 4, 6)).toBeGreaterThan(0.9);
    expect(rate(run.windows.beta, 2, 4)).toBeGreaterThan(0.9);
  }, 60000);

  it('flapping: beta alternates', async () => {
    const run = runVirtual(await load('flapping'), 7, 60);
    const beta = run.windows.beta.map((w) => w.successRate ?? 0);
    expect(beta[0]).toBeGreaterThan(0.85); // 0-60 healthy
    expect(beta[1]).toBeLessThan(0.5); // 60-120 failing
    expect(beta[2]).toBeGreaterThan(0.85); // 120-180 healthy
    expect(beta[3]).toBeLessThan(0.5);
  }, 60000);

  it('bank outage: UPI from ARKB fails on every gateway during the window, other banks do not', async () => {
    const run = runVirtual(await load('bank-outage'), 11);
    for (const gw of ['alpha', 'beta', 'gamma'] as const) {
      const inWindow = [...run.sim.gateways[gw].charges.values()].filter(
        (r) => r.method === 'upi' && r.bank === 'ARKB',
      );
      const outage = (r: { createdAtMs: number }): boolean =>
        r.createdAtMs >= SIM_EPOCH_MS + 150_000 && r.createdAtMs < SIM_EPOCH_MS + 450_000;
      const during = inWindow.filter(outage);
      const after = inWindow.filter((r) => !outage(r));
      expect(during.length).toBeGreaterThan(10);
      expect(after.length).toBeGreaterThan(10);
      expect(
        during.every((r) => r.trueState === 'failed' && r.errorCode === 'bank_unavailable'),
      ).toBe(true);
      const otherBank = [...run.sim.gateways[gw].charges.values()].filter(
        (r) => r.method === 'upi' && r.bank !== 'ARKB',
      );
      expect(otherBank.some((r) => r.decision === 'bank_outage')).toBe(false);
    }
  }, 60000);

  it('ghost storm: gamma produces ghost and late successes, and lost webhooks', async () => {
    const run = runVirtual(await load('ghost-storm'), 99);
    const gamma = [...run.sim.gateways.gamma.charges.values()];
    const ghosts = gamma.filter((r) => r.decision === 'ghost');
    const late = gamma.filter((r) => r.decision === 'late');
    expect(ghosts.length).toBeGreaterThan(100);
    expect(late.length).toBeGreaterThan(10);
    // every ghost and late charge really succeeded, though the client got no response
    expect(ghosts.every((r) => r.trueState === 'succeeded' && r.responseKind === 'timeout')).toBe(
      true,
    );
    expect(late.every((r) => r.trueState === 'succeeded' && r.completeAtMs !== undefined)).toBe(
      true,
    );
    expect(run.sim.gateways.alpha.charges.size).toBeGreaterThan(0);
    expect([...run.sim.gateways.alpha.charges.values()].some((r) => r.decision === 'ghost')).toBe(
      false,
    );
    const dropped = gamma.flatMap((r) => r.webhooks).filter((w) => w.dropped).length;
    expect(dropped).toBeGreaterThan(20);
  }, 60000);

  it('cost tradeoff: beta is cheaper and less reliable on cards', async () => {
    const run = runVirtual(await load('cost-tradeoff'), 21);
    const stats = (gw: 'alpha' | 'beta') => {
      const ok = [...run.sim.gateways[gw].charges.values()].filter(
        (r) => r.trueState === 'succeeded',
      );
      const all = run.sim.gateways[gw].charges.size;
      const feeRate = ok.reduce((s, r) => s + r.feeMinor / r.amountMinor, 0) / ok.length;
      return { success: ok.length / all, feeRate };
    };
    expect(stats('beta').success).toBeLessThan(stats('alpha').success);
    expect(stats('beta').feeRate).toBeLessThan(stats('alpha').feeRate);
  }, 60000);
});
