import { hashBody } from '../core/canonical.js';
import type { Clock } from '../core/clock.js';
import { feeMinor } from '../core/money.js';
import { TokenBucket } from '../core/ratelimit.js';
import { shortId, uniform } from '../core/rng.js';
import {
  bankOf,
  errorBody,
  type ChargeRequest,
  type RefundRequest,
  type VoidRequest,
} from '../model/api.js';
import type { GatewayConfig, GatewayName, MethodName } from '../model/config.js';
import type { ChargeRecord } from '../model/truth.js';
import { decide } from './decide.js';
import { testCase, testDecision } from './testcards.js';
import { injectFaults, NO_FAULTS, settlementRows, type SettlementFaults } from './settlement.js';
import type { WebhookDispatcher } from './webhooks.js';

export interface GatewayContext {
  readonly seed: number;
  readonly clock: Clock;
  readonly configVersion: number;
  readonly webhooks: WebhookDispatcher;
  config(gateway: GatewayName): GatewayConfig;
  /** Notes a payment made with a test card. True for the first gateway that sees it. */
  seenByTest(reference: string, gateway: GatewayName): boolean;
}

/** What a client sees. `timeout` means: no response at all (hang then drop, or reset). */
export type Outcome =
  | {
      kind: 'response';
      http: number;
      body: Record<string, unknown>;
      headers?: Record<string, string>;
    }
  | { kind: 'timeout' };

export interface ChargeResult {
  outcome: Outcome;
  /** Simulated processing time before the response is sent (0 for rejections). */
  latencyMs: number;
  /** For `timeout`: how long to hold the connection before dropping it. */
  hangMs: number;
  timeoutMode: 'hang' | 'reset';
}

export interface RestResult {
  http: number;
  body: Record<string, unknown>;
  headers?: Record<string, string>;
}

const utcDay = (ms: number): string => new Date(ms).toISOString().slice(0, 10);

export class Gateway {
  /** Every charge processed by this gateway, including lost ones (true state `not_found`). */
  readonly charges = new Map<string, ChargeRecord>();
  readonly rejected = { rateLimited: 0, configError: 0, keyReused: 0 };

  /** Mistakes to put in the settlement report (see settlement.ts). */
  settlementFaults: SettlementFaults = NO_FAULTS;

  private readonly refundsByKey = new Map<string, { hash: string; result: RestResult }>();
  private readonly voidsByKey = new Map<string, { hash: string; result: RestResult }>();
  private readonly buckets = new Map<MethodName, TokenBucket>();
  private readonly statusCalls = new Map<string, number>();

  constructor(
    readonly name: GatewayName,
    private readonly ctx: GatewayContext,
  ) {}

  /** The settlement report for a UTC day, and which faults were put into it. */
  settlement(date: string): ReturnType<typeof injectFaults> {
    return injectFaults(
      settlementRows(this.charges.values(), date),
      this.settlementFaults,
      this.ctx.seed,
    );
  }

  charge(key: string, req: ChargeRequest): ChargeResult {
    const cfg = this.ctx.config(this.name);
    const mcfg = cfg.methods[req.method];
    const hash = hashBody(req);
    const existing = this.charges.get(key);

    if (existing !== undefined && existing.trueState !== 'not_found') {
      if (existing.requestHash !== hash) {
        this.rejected.keyReused++;
        return this.reject(
          422,
          errorBody(
            'idempotency_key_reused',
            'Idempotency-Key was used with a different request body',
          ),
          cfg,
        );
      }
      existing.replays++;
      return this.replay(existing, cfg);
    }

    if (!mcfg.supported) {
      this.rejected.configError++;
      return this.reject(
        400,
        errorBody('unsupported_method', `${this.name} does not support ${req.method}`),
        cfg,
      );
    }
    if (!this.takeToken(req.method, mcfg.rateLimit)) {
      this.rejected.rateLimited++;
      return this.reject(429, errorBody('rate_limited', 'Too many requests'), cfg, {
        'retry-after': '1',
      });
    }

    const reference = req.reference ?? key;
    const attempts = (existing?.attempts ?? 0) + 1;
    const bank = bankOf(req.method, req.instrument);
    const test = testCase(req.instrument);
    const chance = decide({
      seed: this.ctx.seed,
      gateway: this.name,
      reference,
      attempt: attempts - 1,
      method: req.method,
      bank,
      cfg: mcfg,
    });
    const d =
      test === null
        ? chance
        : testDecision(test, this.ctx.seenByTest(reference, this.name), chance.latencyMs);
    const now = this.ctx.clock.nowMs();

    const rec: ChargeRecord = existing ?? {
      gateway: this.name,
      key,
      reference,
      method: req.method,
      bank,
      amountMinor: req.amount_minor,
      currency: req.currency,
      requestHash: hash,
      attempts,
      replays: 0,
      createdAtMs: now,
      configVersion: this.ctx.configVersion,
      trueState: 'not_found',
      decision: d.decision,
      responseKind: 'timeout',
      latencyMs: d.latencyMs,
      feeMinor: 0,
      gatewayRef: `${this.name}_ch_${shortId(this.ctx.seed, this.name, key)}`,
      refunds: [],
      webhooks: [],
    };
    rec.attempts = attempts;
    rec.decision = d.decision;
    rec.latencyMs = d.latencyMs;
    rec.configVersion = this.ctx.configVersion;
    rec.requestHash = hash;
    this.charges.set(key, rec);

    const fee = feeMinor(req.amount_minor, mcfg.fees);
    const timeout = (hangMs: number): ChargeResult => ({
      outcome: { kind: 'timeout' },
      latencyMs: hangMs,
      hangMs,
      timeoutMode: cfg.timeoutMode,
    });

    switch (d.decision) {
      case 'lost':
        rec.trueState = 'not_found';
        rec.responseKind = 'timeout';
        return timeout(cfg.timeoutMode === 'hang' ? cfg.timeoutHangMs : 0);
      case 'lost_then_charged':
        rec.trueState = 'not_found'; // and the status API says so, until the money moves
        rec.responseKind = 'timeout';
        this.ctx.clock.schedule(d.lateDelayMs ?? 0, () => {
          this.succeed(rec, fee, this.ctx.clock.nowMs());
        });
        return timeout(cfg.timeoutMode === 'hang' ? cfg.timeoutHangMs : 0);
      case 'ghost':
        // The test card loses the webhook as well, so that only asking can find the charge.
        this.succeed(rec, fee, now, test === null);
        rec.responseKind = 'timeout';
        return timeout(cfg.timeoutMode === 'hang' ? cfg.timeoutHangMs : 0);
      case 'late': {
        rec.trueState = 'pending';
        rec.responseKind = 'timeout';
        rec.completeAtMs = now + (d.lateDelayMs ?? 0);
        this.ctx.clock.schedule(d.lateDelayMs ?? 0, () => {
          this.succeed(rec, fee, this.ctx.clock.nowMs());
        });
        return timeout(cfg.timeoutMode === 'hang' ? cfg.timeoutHangMs : 0);
      }
      case 'succeeded':
        this.succeed(rec, fee, now);
        rec.responseKind = 'succeeded';
        return this.respond(rec, d.latencyMs, cfg);
      case 'declined':
        rec.trueState = 'declined';
        rec.declineCode = d.declineCode ?? 'risk_block';
        rec.responseKind = 'declined';
        this.ctx.webhooks.emit(this.name, rec, 'charge.declined', this.chargeData(rec));
        return this.respond(rec, d.latencyMs, cfg);
      case 'refused_then_charged':
        rec.trueState = 'failed';
        rec.errorCode = d.errorCode ?? 'gateway_error';
        rec.errorHttp = d.errorHttp ?? 502;
        rec.responseKind = 'error';
        if (test === null) {
          this.ctx.webhooks.emit(this.name, rec, 'charge.failed', this.chargeData(rec));
        }
        this.ctx.clock.schedule(d.lateDelayMs ?? 0, () => {
          this.succeed(rec, fee, this.ctx.clock.nowMs());
        });
        return this.respond(rec, d.latencyMs, cfg);
      case 'error':
      case 'bank_outage':
        rec.trueState = 'failed';
        rec.errorCode = d.errorCode ?? 'gateway_error';
        rec.errorHttp = d.errorHttp ?? 502;
        rec.responseKind = 'error';
        this.ctx.webhooks.emit(this.name, rec, 'charge.failed', this.chargeData(rec));
        return this.respond(rec, d.latencyMs, cfg);
    }
  }

  /** GET /charges/{key}: the TRUE status, including charges whose response was lost. */
  getCharge(key: string): RestResult {
    const cfg = this.ctx.config(this.name);
    const rec = this.charges.get(key);
    const n = this.statusCalls.get(key) ?? 0;
    this.statusCalls.set(key, n + 1);
    const errorRate = rec ? cfg.methods[rec.method].statusApiErrorRate : 0;
    if (uniform(this.ctx.seed, this.name, 'status', key, n) < errorRate) {
      return {
        http: 503,
        body: errorBody('status_unavailable', 'Status API temporarily unavailable'),
      };
    }
    if (rec === undefined || rec.trueState === 'not_found') {
      return { http: 404, body: { id: key, status: 'not_found' } };
    }
    return {
      http: 200,
      body: {
        ...this.chargeData(rec),
        refunded_minor: rec.refunds.reduce((sum, r) => sum + r.amountMinor, 0),
        voided: rec.voidedAtMs !== undefined,
      },
    };
  }

  refund(idemKey: string, req: RefundRequest): RestResult {
    const hash = hashBody(req);
    const prior = this.refundsByKey.get(idemKey);
    if (prior) return prior.hash === hash ? prior.result : this.keyReused();

    const rec = this.charges.get(req.charge_id);
    if (rec?.trueState !== 'succeeded') {
      return {
        http: 409,
        body: errorBody('charge_not_refundable', 'Charge is not in a succeeded state'),
      };
    }
    if (rec.voidedAtMs !== undefined) {
      return { http: 409, body: errorBody('charge_voided', 'Charge was voided') };
    }
    const refunded = rec.refunds.reduce((sum, r) => sum + r.amountMinor, 0);
    if (refunded + req.amount_minor > rec.amountMinor) {
      return {
        http: 422,
        body: errorBody('refund_exceeds_captured', 'Refund total would exceed the captured amount'),
      };
    }
    const now = this.ctx.clock.nowMs();
    const id = `${this.name}_rf_${shortId(this.ctx.seed, this.name, idemKey)}`;
    rec.refunds.push({ id, key: idemKey, amountMinor: req.amount_minor, atMs: now });
    const result: RestResult = {
      http: 201,
      body: { id, charge_id: rec.key, status: 'succeeded', amount_minor: req.amount_minor },
    };
    this.refundsByKey.set(idemKey, { hash, result });
    this.ctx.webhooks.emit(this.name, rec, 'refund.succeeded', {
      ...this.chargeData(rec),
      refund_id: id,
      refund_amount_minor: req.amount_minor,
    });
    return result;
  }

  void(idemKey: string, req: VoidRequest): RestResult {
    const hash = hashBody(req);
    const prior = this.voidsByKey.get(idemKey);
    if (prior) return prior.hash === hash ? prior.result : this.keyReused();

    const rec = this.charges.get(req.charge_id);
    if (rec?.trueState !== 'succeeded' || rec.completedAtMs === undefined) {
      return {
        http: 409,
        body: errorBody('charge_not_voidable', 'Charge is not in a succeeded state'),
      };
    }
    if (rec.refunds.length > 0) {
      return {
        http: 409,
        body: errorBody('charge_has_refunds', 'A refunded charge cannot be voided'),
      };
    }
    const now = this.ctx.clock.nowMs();
    // A void is only possible before the charge settles, i.e. on the UTC day it was captured.
    if (utcDay(now) !== utcDay(rec.completedAtMs)) {
      return {
        http: 409,
        body: errorBody('void_window_closed', 'Charge already settled; refund it instead'),
      };
    }
    rec.voidedAtMs = now;
    rec.voidKey = idemKey;
    const result: RestResult = { http: 201, body: { charge_id: rec.key, status: 'voided' } };
    this.voidsByKey.set(idemKey, { hash, result });
    this.ctx.webhooks.emit(this.name, rec, 'void.succeeded', this.chargeData(rec));
    return result;
  }

  // ---- internals -------------------------------------------------------------------------

  private succeed(rec: ChargeRecord, fee: number, now: number, notify = true): void {
    rec.trueState = 'succeeded';
    rec.feeMinor = fee;
    rec.completedAtMs = now;
    if (notify) {
      this.ctx.webhooks.emit(this.name, rec, 'charge.succeeded', this.chargeData(rec));
    }
  }

  private chargeData(rec: ChargeRecord): Record<string, unknown> {
    return {
      id: rec.key,
      reference: rec.reference,
      status: rec.trueState,
      gateway_ref: rec.gatewayRef,
      amount_minor: rec.amountMinor,
      fee_minor: rec.feeMinor,
      currency: rec.currency,
      method: rec.method,
    };
  }

  /** The response a client gets for a processed charge. */
  private respond(rec: ChargeRecord, latencyMs: number, cfg: GatewayConfig): ChargeResult {
    const none = { latencyMs, hangMs: 0, timeoutMode: cfg.timeoutMode };
    switch (rec.trueState) {
      case 'succeeded':
        return { ...none, outcome: { kind: 'response', http: 201, body: this.chargeData(rec) } };
      case 'declined':
        return {
          ...none,
          outcome: {
            kind: 'response',
            http: 402,
            body: { ...this.chargeData(rec), code: rec.declineCode },
          },
        };
      case 'failed':
        return {
          ...none,
          outcome: {
            kind: 'response',
            http: rec.errorHttp ?? 502,
            body: { ...this.chargeData(rec), code: rec.errorCode },
          },
        };
      case 'pending':
        return { ...none, outcome: { kind: 'response', http: 202, body: this.chargeData(rec) } };
      case 'not_found':
        return { ...none, outcome: { kind: 'timeout' }, hangMs: cfg.timeoutHangMs };
    }
  }

  /** Replaying a processed key returns the real result, even if the first response was lost. */
  private replay(rec: ChargeRecord, cfg: GatewayConfig): ChargeResult {
    return this.respond(rec, Math.min(rec.latencyMs, 50), cfg);
  }

  private reject(
    http: number,
    body: Record<string, unknown>,
    cfg: GatewayConfig,
    headers?: Record<string, string>,
  ): ChargeResult {
    return {
      outcome: headers
        ? { kind: 'response', http, body, headers }
        : { kind: 'response', http, body },
      latencyMs: 0,
      hangMs: 0,
      timeoutMode: cfg.timeoutMode,
    };
  }

  private keyReused(): RestResult {
    this.rejected.keyReused++;
    return {
      http: 422,
      body: errorBody(
        'idempotency_key_reused',
        'Idempotency-Key was used with a different request body',
      ),
    };
  }

  private takeToken(method: MethodName, limit: { rps: number; burst: number } | null): boolean {
    if (limit === null) {
      this.buckets.delete(method);
      return true;
    }
    let bucket = this.buckets.get(method);
    if (bucket?.rps !== limit.rps || bucket.burst !== limit.burst) {
      bucket = new TokenBucket(limit.rps, limit.burst, this.ctx.clock);
      this.buckets.set(method, bucket);
    }
    return bucket.tryTake();
  }
}
