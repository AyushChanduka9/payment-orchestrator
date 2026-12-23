import { z } from 'zod';
import { deepMerge } from '../core/merge.js';

// Invented gateway names only; never real brands.
export const GATEWAYS = ['alpha', 'beta', 'gamma'] as const;
export const METHODS = ['card', 'upi', 'netbanking'] as const;
export type GatewayName = (typeof GATEWAYS)[number];
export type MethodName = (typeof METHODS)[number];

const prob = z.number().min(0).max(1);

const latency = z
  .strictObject({ p50Ms: z.number().positive(), p99Ms: z.number().positive() })
  .refine((l) => l.p99Ms >= l.p50Ms, { error: 'p99Ms must be >= p50Ms' });

export const methodBehaviorSchema = z
  .strictObject({
    /** false => the gateway rejects this method with a config error (unsupported_method). */
    supported: z.boolean(),
    /** Probability that a normally processed charge succeeds. */
    successRate: prob,
    /** Of the failures, the share that are hard declines (the rest are gateway errors). */
    declineShare: prob,
    latency,
    /** Request lost: nothing was charged and the client never gets a response. */
    timeoutProb: prob,
    /** The charge SUCCEEDS but the response is lost (the double-charge trap). */
    ghostProb: prob,
    /** The response is lost, the charge stays pending, then succeeds after a delay. */
    lateCompletion: z.strictObject({
      prob,
      delayMs: z
        .strictObject({ min: z.number().int().nonnegative(), max: z.number().int().nonnegative() })
        .refine((d) => d.max >= d.min, { error: 'max must be >= min' }),
    }),
    /** The gateway takes back a "no": it charges after having said that it did not. */
    changesMind: z.strictObject({
      /** Share of the gateway errors (clear refusals) that go through later. */
      refusedProb: prob,
      /** Share of the lost requests ("not found") that go through later. */
      lostProb: prob,
      /** How long after the request (log-normal). */
      delay: latency,
    }),
    /** Probability that GET /charges/{key} itself fails with a 503. */
    statusApiErrorRate: prob,
    fees: z.strictObject({
      bps: z.number().int().min(0).max(10000),
      fixedMinor: z.number().int().nonnegative(),
    }),
    rateLimit: z
      .strictObject({ rps: z.number().positive(), burst: z.number().int().min(1) })
      .nullable(),
    /** Banks (UPI/netbanking) or card networks that always fail on this gateway. */
    outageBanks: z.array(z.string().min(1)),
  })
  .refine((m) => m.ghostProb + m.lateCompletion.prob + m.timeoutProb <= 1, {
    error: 'ghostProb + lateCompletion.prob + timeoutProb must be <= 1',
  });

export const gatewayConfigSchema = z.strictObject({
  methods: z.strictObject({
    card: methodBehaviorSchema,
    upi: methodBehaviorSchema,
    netbanking: methodBehaviorSchema,
  }),
  webhook: z.strictObject({
    enabled: z.boolean(),
    delay: latency,
    dropRate: prob,
    dupRate: prob,
    /** Extra random delay up to this window, which makes events arrive out of order. */
    reorderWindowMs: z.number().int().nonnegative(),
  }),
  timeoutMode: z.enum(['hang', 'reset']),
  timeoutHangMs: z.number().int().nonnegative(),
});

export type MethodBehavior = z.infer<typeof methodBehaviorSchema>;
export type GatewayConfig = z.infer<typeof gatewayConfigSchema>;

function method(
  overrides: Partial<MethodBehavior> & Pick<MethodBehavior, 'fees' | 'successRate'>,
): MethodBehavior {
  return {
    supported: true,
    declineShare: 0.6,
    latency: { p50Ms: 300, p99Ms: 1500 },
    timeoutProb: 0.002,
    ghostProb: 0,
    lateCompletion: { prob: 0, delayMs: { min: 5000, max: 20000 } },
    changesMind: { refusedProb: 0, lostProb: 0, delay: { p50Ms: 5000, p99Ms: 20000 } },
    statusApiErrorRate: 0,
    rateLimit: null,
    outageBanks: [],
    ...overrides,
  };
}

const DEFAULTS: Record<GatewayName, GatewayConfig> = {
  alpha: {
    methods: {
      card: method({ successRate: 0.96, fees: { bps: 200, fixedMinor: 200 } }),
      upi: method({ successRate: 0.97, fees: { bps: 30, fixedMinor: 0 } }),
      netbanking: method({ successRate: 0.94, fees: { bps: 150, fixedMinor: 100 } }),
    },
    webhook: {
      enabled: true,
      delay: { p50Ms: 200, p99Ms: 1000 },
      dropRate: 0,
      dupRate: 0,
      reorderWindowMs: 0,
    },
    timeoutMode: 'hang',
    timeoutHangMs: 15000,
  },
  beta: {
    methods: {
      card: method({
        successRate: 0.95,
        latency: { p50Ms: 350, p99Ms: 1800 },
        fees: { bps: 190, fixedMinor: 200 },
      }),
      upi: method({
        successRate: 0.96,
        latency: { p50Ms: 250, p99Ms: 1200 },
        fees: { bps: 25, fixedMinor: 0 },
      }),
      netbanking: method({
        successRate: 0.93,
        latency: { p50Ms: 500, p99Ms: 2500 },
        fees: { bps: 140, fixedMinor: 100 },
      }),
    },
    webhook: {
      enabled: true,
      delay: { p50Ms: 300, p99Ms: 1500 },
      dropRate: 0,
      dupRate: 0,
      reorderWindowMs: 0,
    },
    timeoutMode: 'hang',
    timeoutHangMs: 15000,
  },
  gamma: {
    methods: {
      card: method({
        successRate: 0.94,
        latency: { p50Ms: 400, p99Ms: 2000 },
        fees: { bps: 210, fixedMinor: 200 },
      }),
      upi: method({
        successRate: 0.95,
        latency: { p50Ms: 280, p99Ms: 1400 },
        fees: { bps: 35, fixedMinor: 0 },
      }),
      netbanking: method({
        successRate: 0.92,
        latency: { p50Ms: 550, p99Ms: 2800 },
        fees: { bps: 160, fixedMinor: 100 },
      }),
    },
    webhook: {
      enabled: true,
      delay: { p50Ms: 400, p99Ms: 2000 },
      dropRate: 0,
      dupRate: 0,
      reorderWindowMs: 0,
    },
    timeoutMode: 'hang',
    timeoutHangMs: 15000,
  },
};

export function defaultGatewayConfig(name: GatewayName): GatewayConfig {
  return structuredClone(DEFAULTS[name]);
}

/** Merge a partial config over a full one and validate the result (unknown keys are rejected). */
export function applyConfigPatch(base: GatewayConfig, patch: unknown): GatewayConfig {
  return gatewayConfigSchema.parse(deepMerge(base, patch));
}

export function methodOf(instrumentMethod: string): MethodName | undefined {
  return METHODS.find((m) => m === instrumentMethod);
}
