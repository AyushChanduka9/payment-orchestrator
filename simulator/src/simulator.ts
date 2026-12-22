import type { Clock } from './core/clock.js';
import { Gateway } from './gateway/gateway.js';
import { TEST_SETTLE_MS } from './gateway/testcards.js';
import { WebhookDispatcher, type WebhookSink } from './gateway/webhooks.js';
import {
  GATEWAYS,
  applyConfigPatch,
  defaultGatewayConfig,
  type GatewayConfig,
  type GatewayName,
} from './model/config.js';
import type { ChargeRecord } from './model/truth.js';

export interface SimulatorOptions {
  seed: number;
  clock: Clock;
  sink: WebhookSink | null;
  /** e.g. http://payments-api:8080/v1/gateways ; webhooks go to `${base}/${gateway}/webhooks`. */
  webhookBaseUrl: string;
  webhookSecrets: Record<GatewayName, string>;
}

/** Everything one simulator run owns: clock, seed, per-gateway config and state, ground truth. */
export class Simulator {
  seed: number;
  configVersion = 0;
  gateways!: Record<GatewayName, Gateway>;
  webhooks!: WebhookDispatcher;
  readonly clock: Clock;
  private configs!: Record<GatewayName, GatewayConfig>;
  private firstGateway = new Map<string, GatewayName>();
  private testsSettleAtMs = 0;

  constructor(private readonly opts: SimulatorOptions) {
    this.seed = opts.seed;
    this.clock = opts.clock;
    this.reset(opts.seed);
  }

  /** Throw away all state (charges, ground truth, scheduled tasks) and start again from `seed`. */
  reset(seed: number): void {
    this.clock.cancelAll();
    this.seed = seed;
    this.configVersion = 0;
    this.firstGateway = new Map();
    this.testsSettleAtMs = 0;
    this.configs = {
      alpha: defaultGatewayConfig('alpha'),
      beta: defaultGatewayConfig('beta'),
      gamma: defaultGatewayConfig('gamma'),
    };
    this.webhooks = new WebhookDispatcher(
      this,
      this.opts.sink,
      this.opts.webhookBaseUrl,
      this.opts.webhookSecrets,
    );
    this.gateways = {
      alpha: new Gateway('alpha', this),
      beta: new Gateway('beta', this),
      gamma: new Gateway('gamma', this),
    };
  }

  seenByTest(reference: string, gateway: GatewayName): boolean {
    this.testsSettleAtMs = this.clock.nowMs() + TEST_SETTLE_MS;
    const first = this.firstGateway.get(reference) ?? gateway;
    this.firstGateway.set(reference, first);
    return first === gateway;
  }

  /** The engine may still ask about a test payment, so its charge must not be forgotten yet. */
  testsUnderWay(): boolean {
    return this.clock.nowMs() < this.testsSettleAtMs;
  }

  config(gateway: GatewayName): GatewayConfig {
    return this.configs[gateway];
  }

  /** Replace a gateway's whole config (validated). Bumps the config version. */
  setConfig(gateway: GatewayName, config: GatewayConfig): void {
    this.configs[gateway] = config;
    this.configVersion++;
  }

  /** Merge a partial config over the current one (validated; unknown keys are rejected). */
  patchConfig(gateway: GatewayName, patch: unknown): GatewayConfig {
    const next = applyConfigPatch(this.configs[gateway], patch);
    this.setConfig(gateway, next);
    return next;
  }

  records(): ChargeRecord[] {
    return GATEWAYS.flatMap((g) => [...this.gateways[g].charges.values()]);
  }
}
