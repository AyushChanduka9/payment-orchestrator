import { VirtualClock } from './core/clock.js';
import { CaptureSink } from './gateway/webhooks.js';
import type { ChargeRequest } from './model/api.js';
import { SIM_EPOCH_MS, DEV_SECRETS } from './scenario/runner.js';
import { Simulator } from './simulator.js';

/** A simulator on a virtual clock with an in-memory webhook sink, for tests. */
export function makeSim(seed = 1): { sim: Simulator; clock: VirtualClock; sink: CaptureSink } {
  const clock = new VirtualClock(SIM_EPOCH_MS);
  const sink = new CaptureSink();
  const sim = new Simulator({
    seed,
    clock,
    sink,
    webhookBaseUrl: 'http://engine.test/v1/gateways',
    webhookSecrets: DEV_SECRETS,
  });
  return { sim, clock, sink };
}

export function cardCharge(
  reference: string,
  amount = 10000,
  instrument = '411111',
): ChargeRequest {
  return { amount_minor: amount, currency: 'INR', method: 'card', instrument, reference };
}

/** Patch that makes every charge succeed cleanly (no random losses), for deterministic tests. */
export const CLEAN_CARD = {
  methods: { card: { successRate: 1, timeoutProb: 0, ghostProb: 0 } },
} as const;
