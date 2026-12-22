import Fastify, { type FastifyInstance } from 'fastify';
import { RealClock } from './core/clock.js';
import { HttpWebhookSink } from './gateway/webhooks.js';
import type { GatewayName } from './model/config.js';
import { gatewayRoutes } from './routes/gateway.js';
import { simRoutes } from './routes/sim.js';
import { DEV_SECRETS } from './scenario/runner.js';
import { Simulator } from './simulator.js';

export interface ServerOptions {
  sim?: Simulator;
  scenarioDir?: string;
  seed?: number;
  /** Where signed webhooks are sent (`${base}/${gateway}/webhooks`). Unset => webhooks are off. */
  webhookBaseUrl?: string;
  /** Default: the published dev secrets. */
  webhookSecrets?: Record<GatewayName, string>;
  logger?: boolean;
  /** Where the dashboard's scenario runs send their payments. Unset => such runs are refused. */
  drive?: { api: string; key: string; pollMs?: number };
}

export function buildServer(opts: ServerOptions = {}): FastifyInstance {
  const app = Fastify({
    logger: opts.logger === false ? false : { level: process.env['LOG_LEVEL'] ?? 'info' },
  });
  const sim =
    opts.sim ??
    new Simulator({
      seed: opts.seed ?? 1,
      clock: new RealClock(),
      sink: opts.webhookBaseUrl ? new HttpWebhookSink() : null,
      webhookBaseUrl: opts.webhookBaseUrl ?? '',
      webhookSecrets: opts.webhookSecrets ?? DEV_SECRETS,
    });

  app.get('/health', () => ({ status: 'UP', service: 'simulator' }));
  gatewayRoutes(app, sim);
  simRoutes(app, sim, opts.scenarioDir ?? '../bench/scenarios', opts.drive);
  return app;
}
