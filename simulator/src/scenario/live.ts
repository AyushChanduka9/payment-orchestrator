import { randomUUID } from 'node:crypto';
import type { Outcome } from './drive.js';
import type { TrafficItem } from './traffic.js';

export interface LiveOptions {
  api: string;
  /** Merchant API key of the engine. */
  key: string;
  items: readonly TrafficItem[];
  /** How long unsettled payments are followed after the last one was sent. */
  settleMs?: number;
  pollMs?: number;
}

interface View {
  id: string;
  state: string;
  attempts: { gateway: string }[];
}

const SETTLED = new Set(['captured', 'failed', 'needs_review', 'refunded']);
const sleep = (ms: number): Promise<void> => new Promise((r) => setTimeout(r, Math.max(0, ms)));

/**
 * One merchant sending a scenario's traffic to the engine in real time, then waiting until every
 * payment has settled. The waiting matters: the next scenario resets the simulator, and a gateway
 * that has forgotten a charge would tell the engine "never charged" about real money.
 */
export class LiveRun {
  readonly outcomes: (Outcome & { id: string })[] = [];
  readonly problems: string[] = [];
  phase: 'sending' | 'settling' | 'done' = 'sending';
  sent = 0;
  errors = 0;
  refunds = 0;
  private stopped = false;
  private readonly run = randomUUID();

  constructor(private readonly opts: LiveOptions) {}

  /** Sends nothing more. What was already sent is still followed to its end. */
  stop(): void {
    this.stopped = true;
  }

  async start(): Promise<void> {
    const t0 = Date.now();
    const inFlight: Promise<void>[] = [];
    for (const t of this.opts.items) {
      while (!this.stopped && Date.now() < t0 + t.atMs) {
        await sleep(Math.min(200, t0 + t.atMs - Date.now()));
      }
      if (this.stopped) break;
      this.sent++;
      inFlight.push(this.send(t));
    }
    this.phase = 'settling';
    await Promise.all(inFlight);
    await this.settle();
    this.phase = 'done';
  }

  private post(urlPath: string, key: string, body: object): Promise<Response> {
    return fetch(`${this.opts.api}${urlPath}`, {
      method: 'POST',
      headers: {
        authorization: `Bearer ${this.opts.key}`,
        'content-type': 'application/json',
        'idempotency-key': `${this.run}-${key}`,
      },
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(30_000),
    });
  }

  private async send(t: TrafficItem): Promise<void> {
    try {
      const res = await this.post('/v1/payments', t.reference, {
        amount_minor: t.amountMinor,
        currency: t.currency,
        method: t.method,
        instrument: t.instrument,
        customer_ref: t.reference,
      });
      if (!res.ok) throw new Error(`HTTP ${String(res.status)}`);
      const v = (await res.json()) as View;
      this.outcomes.push({
        atMs: t.atMs,
        id: v.id,
        firstGateway: v.attempts[0]?.gateway ?? null,
        state: v.state,
        attempts: v.attempts.length,
      });
      if (t.refund !== null && v.state === 'captured') {
        await sleep(t.refund.afterMs);
        const r = await this.post(`/v1/payments/${v.id}/refunds`, `rf-${t.reference}`, {
          amount_minor: t.refund.amountMinor,
        });
        if (!r.ok) throw new Error(`refund: HTTP ${String(r.status)}`);
        this.refunds++;
      }
    } catch (e) {
      this.errors++;
      if (this.problems.length < 5) this.problems.push(`${t.reference}: ${String(e)}`);
    }
  }

  private async settle(): Promise<void> {
    const until = Date.now() + (this.opts.settleMs ?? 90_000); // the resolution deadline is 60 s
    for (;;) {
      const open = this.outcomes.filter((o) => !SETTLED.has(o.state));
      if (open.length === 0 || Date.now() > until) return;
      await sleep(this.opts.pollMs ?? 2000);
      for (const o of open) {
        try {
          const res = await fetch(`${this.opts.api}/v1/payments/${o.id}`, {
            headers: { authorization: `Bearer ${this.opts.key}` },
            signal: AbortSignal.timeout(10_000),
          });
          if (!res.ok) continue;
          const v = (await res.json()) as View;
          o.state = v.state;
          o.attempts = v.attempts.length;
        } catch {
          // asked again on the next round
        }
      }
    }
  }
}
