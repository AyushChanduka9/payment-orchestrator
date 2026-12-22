import { canonicalJson, sha256Hex } from '../core/canonical.js';
import { GATEWAYS, METHODS, type GatewayName, type MethodName } from '../model/config.js';
import type { ChargeRecord } from '../model/truth.js';
import type { Simulator } from '../simulator.js';

const cmp = (a: string, b: string): number => (a < b ? -1 : a > b ? 1 : 0);

export function sortedRecords(sim: Simulator): ChargeRecord[] {
  return sim.records().sort((a, b) => cmp(a.gateway, b.gateway) || cmp(a.key, b.key));
}

/** One JSON object per line, in a stable order. */
export function groundTruthNdjson(sim: Simulator): string {
  return sortedRecords(sim)
    .map((r) => canonicalJson(r))
    .join('\n')
    .concat('\n');
}

/**
 * SHA-256 over the ground truth plus per-gateway rejection counters. Identical hashes mean
 * identical runs. Meaningful in virtual time, where timestamps are deterministic as well.
 */
export function groundTruthHash(sim: Simulator): string {
  const rejected = GATEWAYS.map((g) => ({ g, ...sim.gateways[g].rejected }));
  return sha256Hex(groundTruthNdjson(sim) + canonicalJson(rejected));
}

/** What really happened to one payment, and what the engine was told about it. For the checkout. */
export function chargesOf(sim: Simulator, reference: string): Record<string, unknown>[] {
  return sim
    .records()
    .filter((r) => r.reference === reference)
    .sort((a, b) => a.createdAtMs - b.createdAtMs)
    .map((r) => {
      const returned =
        r.voidedAtMs !== undefined
          ? r.amountMinor
          : r.refunds.reduce((sum, refund) => sum + refund.amountMinor, 0);
      return {
        gateway: r.gateway,
        told: r.responseKind,
        truth: r.trueState,
        amount_minor: r.amountMinor,
        kept_minor: r.trueState === 'succeeded' ? r.amountMinor - returned : 0,
      };
    });
}

interface Tally {
  attempts: number;
  succeeded: number;
  successRate: number | null;
}

function tally(records: ChargeRecord[]): Tally {
  const succeeded = records.filter(
    (r) => r.trueState === 'succeeded' || r.trueState === 'pending',
  ).length;
  return {
    attempts: records.length,
    succeeded,
    successRate: records.length ? succeeded / records.length : null,
  };
}

export function summary(sim: Simulator): Record<string, unknown> {
  const records = sortedRecords(sim);
  const byGateway: Record<string, unknown> = {};
  for (const g of GATEWAYS) {
    const mine = records.filter((r) => r.gateway === g);
    const countBy = (f: (r: ChargeRecord) => string): Record<string, number> => {
      const out: Record<string, number> = {};
      for (const r of mine) out[f(r)] = (out[f(r)] ?? 0) + 1;
      return out;
    };
    const webhooks = mine.flatMap((r) => r.webhooks);
    byGateway[g] = {
      charges: mine.length,
      trueState: countBy((r) => r.trueState),
      decision: countBy((r) => r.decision),
      responseKind: countBy((r) => r.responseKind),
      byMethod: Object.fromEntries(
        METHODS.map((m) => [m, tally(mine.filter((r) => r.method === m))]),
      ),
      overall: tally(mine),
      rejected: sim.gateways[g].rejected,
      refunds: mine.reduce((n, r) => n + r.refunds.length, 0),
      voids: mine.filter((r) => r.voidedAtMs !== undefined).length,
      webhooks: {
        planned: webhooks.length,
        dropped: webhooks.filter((w) => w.dropped).length,
        duplicated: webhooks.filter((w) => w.duplicated).length,
        deliveries: webhooks.reduce((n, w) => n + w.deliveries.length, 0),
        failedDeliveries: webhooks.reduce(
          (n, w) => n + w.deliveries.filter((d) => !d.ok).length,
          0,
        ),
      },
    };
  }
  return { seed: sim.seed, records: records.length, byGateway, hash: groundTruthHash(sim) };
}

/** Success rate per gateway per time window (windows are measured from `startMs`). */
export function windows(
  sim: Simulator,
  startMs: number,
  windowMs: number,
): Record<GatewayName, { fromMs: number; attempts: number; successRate: number | null }[]> {
  const out = {} as Record<
    GatewayName,
    { fromMs: number; attempts: number; successRate: number | null }[]
  >;
  for (const g of GATEWAYS) {
    const buckets = new Map<number, ChargeRecord[]>();
    for (const r of sim.gateways[g].charges.values()) {
      const idx = Math.floor((r.createdAtMs - startMs) / windowMs);
      buckets.set(idx, [...(buckets.get(idx) ?? []), r]);
    }
    out[g] = [...buckets.entries()]
      .sort(([a], [b]) => a - b)
      .map(([idx, rs]) => ({ fromMs: idx * windowMs, ...tally(rs) }));
  }
  return out;
}

export type { MethodName };
