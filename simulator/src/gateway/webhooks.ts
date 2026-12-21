import { createHmac } from 'node:crypto';
import { logNormal, shortId, uniform } from '../core/rng.js';
import type { Clock } from '../core/clock.js';
import type { GatewayConfig, GatewayName } from '../model/config.js';
import type { ChargeRecord, WebhookTruth } from '../model/truth.js';

export interface DeliveryResult {
  ok: boolean;
  httpStatus: number | null;
}

export interface WebhookSink {
  send(request: {
    url: string;
    headers: Record<string, string>;
    body: string;
  }): DeliveryResult | Promise<DeliveryResult>;
}

export interface WebhookContext {
  readonly seed: number;
  readonly clock: Clock;
  config(gateway: GatewayName): GatewayConfig;
}

export function sign(secret: string, body: string): string {
  return `sha256=${createHmac('sha256', secret).update(body).digest('hex')}`;
}

/**
 * Plans each webhook (drop, duplicate, delay, reorder) from deterministic draws, schedules the
 * delivery on the simulator clock and records the planned and actual fate in the ground truth.
 */
export class WebhookDispatcher {
  constructor(
    private readonly ctx: WebhookContext,
    private readonly sink: WebhookSink | null,
    private readonly baseUrl: string,
    private readonly secrets: Record<GatewayName, string>,
  ) {}

  emit(gateway: GatewayName, rec: ChargeRecord, type: string, data: Record<string, unknown>): void {
    const cfg = this.ctx.config(gateway).webhook;
    if (!cfg.enabled || this.sink === null) return;

    const { seed, clock } = this.ctx;
    const n = rec.webhooks.filter((w) => w.type === type).length;
    const eventId = `evt_${shortId(seed, gateway, rec.key, type, n)}`;
    const u = (purpose: string): number => uniform(seed, gateway, 'wh', eventId, purpose);

    const reorder = cfg.reorderWindowMs > 0 ? Math.round(u('reorder') * cfg.reorderWindowMs) : 0;
    const delayMs =
      Math.round(logNormal(cfg.delay.p50Ms, cfg.delay.p99Ms, u('d1'), u('d2'))) + reorder;
    const dropped = u('drop') < cfg.dropRate;
    const duplicated = !dropped && u('dup') < cfg.dupRate;

    const truth: WebhookTruth = {
      eventId,
      type,
      dropped,
      duplicated,
      plannedDelayMs: delayMs,
      deliveries: [],
    };
    rec.webhooks.push(truth);
    if (dropped) return;

    const body = JSON.stringify({
      event_id: eventId,
      type,
      created_at: new Date(clock.nowMs()).toISOString(),
      data,
    });
    const deliver = (): void => {
      this.deliver(gateway, truth, body);
    };
    clock.schedule(delayMs, deliver);
    if (duplicated) {
      const extra = Math.round(logNormal(cfg.delay.p50Ms, cfg.delay.p99Ms, u('x1'), u('x2')));
      clock.schedule(delayMs + extra, deliver);
    }
  }

  private deliver(gateway: GatewayName, truth: WebhookTruth, body: string): void {
    if (this.sink === null) return;
    const atMs = this.ctx.clock.nowMs();
    const record = (r: DeliveryResult): void => {
      truth.deliveries.push({ atMs, ok: r.ok, httpStatus: r.httpStatus });
    };
    const result = this.sink.send({
      url: `${this.baseUrl}/${gateway}/webhooks`,
      headers: {
        'content-type': 'application/json',
        'x-signature': sign(this.secrets[gateway], body),
      },
      body,
    });
    if (result instanceof Promise) {
      void result.then(record, () => {
        record({ ok: false, httpStatus: null });
      });
    } else {
      record(result);
    }
  }
}

/** Real delivery over HTTP. Failures are recorded, not retried (see DECISIONS). */
export class HttpWebhookSink implements WebhookSink {
  async send(request: {
    url: string;
    headers: Record<string, string>;
    body: string;
  }): Promise<DeliveryResult> {
    try {
      const res = await fetch(request.url, {
        method: 'POST',
        headers: request.headers,
        body: request.body,
        signal: AbortSignal.timeout(5000),
      });
      return { ok: res.ok, httpStatus: res.status };
    } catch {
      return { ok: false, httpStatus: null };
    }
  }
}

/** In-memory sink for tests and virtual runs. */
export class CaptureSink implements WebhookSink {
  readonly received: { url: string; headers: Record<string, string>; body: string }[] = [];
  constructor(private readonly status = 200) {}
  send(request: { url: string; headers: Record<string, string>; body: string }): DeliveryResult {
    this.received.push(request);
    return { ok: this.status >= 200 && this.status < 300, httpStatus: this.status };
  }
}
