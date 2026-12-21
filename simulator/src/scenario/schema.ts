import { z } from 'zod';
import { deepMerge } from '../core/merge.js';
import {
  GATEWAYS,
  applyConfigPatch,
  defaultGatewayConfig,
  type GatewayConfig,
  type GatewayName,
} from '../model/config.js';

const prob = z.number().min(0).max(1);
const gatewayEnum = z.enum(GATEWAYS);
const patch = z.record(z.string(), z.unknown());

const timelineEntry = z.union([
  z.strictObject({ atSec: z.number().nonnegative(), gateway: gatewayEnum, patch }),
  z.strictObject({ atSec: z.number().nonnegative(), gateway: gatewayEnum, reset: z.literal(true) }),
]);

export const scenarioSchema = z.strictObject({
  name: z.string().regex(/^[a-z0-9-]+$/),
  version: z.number().int().positive(),
  description: z.string().min(1),
  seed: z.number().int().nonnegative(),
  durationSec: z.number().int().positive(),
  /** Initial config patches over the built-in defaults, per gateway. */
  gateways: z.partialRecord(gatewayEnum, patch),
  /** Config changes during the run. `reset` returns a gateway to its initial config. */
  timeline: z.array(timelineEntry),
  traffic: z.strictObject({
    phases: z
      .array(
        z.strictObject({ fromSec: z.number().nonnegative(), ratePerSec: z.number().positive() }),
      )
      .min(1),
    methodMix: z
      .strictObject({
        card: z.number().nonnegative(),
        upi: z.number().nonnegative(),
        netbanking: z.number().nonnegative(),
      })
      .refine((m) => m.card + m.upi + m.netbanking > 0, {
        error: 'methodMix must not be all zero',
      }),
    amount: z
      .strictObject({ minMinor: z.number().int().min(1), maxMinor: z.number().int().min(1) })
      .refine((a) => a.maxMinor >= a.minMinor, { error: 'maxMinor must be >= minMinor' }),
    currency: z.string().length(3),
    refundRate: prob,
    gatewayWeights: z.partialRecord(gatewayEnum, z.number().nonnegative()).optional(),
    banks: z.array(z.string().min(1)).min(1).optional(),
  }),
});

export type Scenario = z.infer<typeof scenarioSchema>;

/** Each gateway's config at the start of the run: defaults plus the scenario's patches. */
export function baselineConfigs(s: Scenario): Record<GatewayName, GatewayConfig> {
  const out = {} as Record<GatewayName, GatewayConfig>;
  for (const g of GATEWAYS) out[g] = applyConfigPatch(defaultGatewayConfig(g), s.gateways[g] ?? {});
  return out;
}

/** Parse a scenario and dry-run its config patches so a bad file fails at load time, not mid-run. */
export function parseScenario(raw: unknown): Scenario {
  const s = scenarioSchema.parse(raw);
  const current = baselineConfigs(s);
  const base = structuredClone(current);
  for (const e of [...s.timeline].sort((a, b) => a.atSec - b.atSec)) {
    if (e.atSec > s.durationSec)
      throw new Error(`timeline entry at ${String(e.atSec)}s is after durationSec`);
    current[e.gateway] =
      'reset' in e
        ? structuredClone(base[e.gateway])
        : applyConfigPatch(current[e.gateway], deepMerge({}, e.patch));
  }
  return s;
}
