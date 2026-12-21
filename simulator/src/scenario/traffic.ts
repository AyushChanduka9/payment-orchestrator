import { mulberry32, seedFromString } from '../core/rng.js';
import { GATEWAYS, METHODS, type GatewayName, type MethodName } from '../model/config.js';
import type { Scenario } from './schema.js';

export interface TrafficItem {
  atMs: number;
  reference: string;
  gateway: GatewayName;
  method: MethodName;
  instrument: string;
  amountMinor: number;
  currency: string;
  refund: { afterMs: number; amountMinor: number } | null;
}

const DEFAULT_BANKS = ['ARKB', 'BRLN', 'CRST', 'DLTA', 'EMRD'];

function pick<T>(items: readonly T[], weights: readonly number[], u: number): T {
  const total = weights.reduce((a, b) => a + b, 0);
  let acc = 0;
  for (let i = 0; i < items.length; i++) {
    acc += (weights[i] ?? 0) / total;
    if (u < acc) return items[i] as T;
  }
  return items[items.length - 1] as T;
}

/**
 * Deterministic stand-in for a merchant: Poisson arrivals at the scenario's rate, with a seeded
 * mix of methods, amounts, banks and target gateways. Same scenario + seed => same list.
 * (The engine's own routing replaces the gateway choice from Phase 3 on.)
 */
export function generateTraffic(s: Scenario, seed: number): TrafficItem[] {
  const rand = mulberry32(seedFromString(`${String(seed)}|traffic`));
  const t = s.traffic;
  const banks = t.banks ?? DEFAULT_BANKS;
  const gatewayWeights = GATEWAYS.map((g) => t.gatewayWeights?.[g] ?? 1);
  const methodWeights = METHODS.map((m) => t.methodMix[m]);
  const phases = [...t.phases].sort((a, b) => a.fromSec - b.fromSec);
  const items: TrafficItem[] = [];
  let seq = 0;

  phases.forEach((phase, i) => {
    const endMs = (phases[i + 1]?.fromSec ?? s.durationSec) * 1000;
    let at = phase.fromSec * 1000;
    for (;;) {
      at += (-Math.log(1 - rand()) / phase.ratePerSec) * 1000;
      if (at >= endMs) break;
      seq++;
      const method = pick(METHODS, methodWeights, rand());
      const bank = pick(
        banks,
        banks.map(() => 1),
        rand(),
      );
      const instrument =
        method === 'card'
          ? `${rand() < 0.5 ? '4' : '5'}${String(Math.floor(rand() * 100000)).padStart(5, '0')}`
          : method === 'upi'
            ? `user${String(seq)}@${bank.toLowerCase()}`
            : bank;
      const amountMinor =
        t.amount.minMinor + Math.floor(rand() * (t.amount.maxMinor - t.amount.minMinor + 1));
      const wantsRefund = rand() < t.refundRate;
      const refundShare = 0.25 + rand() * 0.75;
      const refundAfter = 1000 + Math.floor(rand() * 30000);
      items.push({
        atMs: Math.round(at),
        reference: `ord-${String(seq).padStart(6, '0')}`,
        gateway: pick(GATEWAYS, gatewayWeights, rand()),
        method,
        instrument,
        amountMinor,
        currency: t.currency,
        refund: wantsRefund
          ? {
              afterMs: refundAfter,
              amountMinor: Math.max(1, Math.floor(amountMinor * refundShare)),
            }
          : null,
      });
    }
  });
  return items;
}
