import { VirtualClock, type Cancel } from '../core/clock.js';
import { CaptureSink } from '../gateway/webhooks.js';
import { GATEWAYS, type GatewayName } from '../model/config.js';
import { Simulator } from '../simulator.js';
import { groundTruthHash, summary, windows } from '../truth/truth.js';
import { baselineConfigs, type Scenario } from './schema.js';
import { generateTraffic, type TrafficItem } from './traffic.js';

/** Virtual runs start at a fixed instant, so timestamps (and settlement dates) are reproducible. */
export const SIM_EPOCH_MS = Date.UTC(2026, 0, 1);

export const DEV_SECRETS: Record<GatewayName, string> = {
  alpha: 'whsec_alpha_dev',
  beta: 'whsec_beta_dev',
  gamma: 'whsec_gamma_dev',
};

/**
 * Reset the simulator to `seed`, load the scenario's starting config and schedule its timeline
 * on the simulator's clock (t = 0 is "now"). Traffic is not started here: in live runs it comes
 * from outside (the engine); virtual runs schedule it with `scheduleTraffic`.
 *
 * Returns how to end it early: the rest of the timeline is dropped and the gateways go back to their
 * starting config. Charges and webhooks in flight are left alone, because the engine still needs
 * them.
 */
export function startScenario(sim: Simulator, scenario: Scenario, seed: number): Cancel {
  sim.reset(seed);
  const baseline = baselineConfigs(scenario);
  for (const g of GATEWAYS) sim.setConfig(g, structuredClone(baseline[g]));
  const cancels = scenario.timeline.map((entry) =>
    sim.clock.schedule(entry.atSec * 1000, () => {
      if ('reset' in entry) sim.setConfig(entry.gateway, structuredClone(baseline[entry.gateway]));
      else sim.patchConfig(entry.gateway, entry.patch);
    }),
  );
  return () => {
    for (const cancel of cancels) cancel();
    for (const g of GATEWAYS) sim.setConfig(g, structuredClone(baseline[g]));
  };
}

export function scheduleTraffic(sim: Simulator, items: TrafficItem[]): void {
  for (const item of items) {
    sim.clock.schedule(item.atMs, () => {
      const gw = sim.gateways[item.gateway];
      const result = gw.charge(`idem-${item.reference}`, {
        amount_minor: item.amountMinor,
        currency: item.currency,
        method: item.method,
        instrument: item.instrument,
        reference: item.reference,
      });
      const refund = item.refund;
      if (refund && result.outcome.kind === 'response' && result.outcome.http === 201) {
        sim.clock.schedule(refund.afterMs, () => {
          gw.refund(`rf-${item.reference}`, {
            charge_id: `idem-${item.reference}`,
            amount_minor: refund.amountMinor,
          });
        });
      }
    });
  }
}

export interface VirtualRun {
  sim: Simulator;
  hash: string;
  summary: Record<string, unknown>;
  windows: ReturnType<typeof windows>;
}

/** Run a whole scenario headless in simulated time. Same scenario + seed => same `hash`. */
export function runVirtual(scenario: Scenario, seed: number, windowSec = 60): VirtualRun {
  const clock = new VirtualClock(SIM_EPOCH_MS);
  const sim = new Simulator({
    seed,
    clock,
    sink: new CaptureSink(),
    webhookBaseUrl: 'http://engine.invalid/v1/gateways',
    webhookSecrets: DEV_SECRETS,
  });
  startScenario(sim, scenario, seed);
  scheduleTraffic(sim, generateTraffic(scenario, seed));
  clock.runUntil(SIM_EPOCH_MS + scenario.durationSec * 1000);
  clock.runAll(); // let in-flight webhooks and late completions finish
  return {
    sim,
    hash: groundTruthHash(sim),
    summary: summary(sim),
    windows: windows(sim, SIM_EPOCH_MS, windowSec * 1000),
  };
}
