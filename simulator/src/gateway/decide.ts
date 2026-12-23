import { logNormal, uniform } from '../core/rng.js';
import type { GatewayName, MethodBehavior, MethodName } from '../model/config.js';
import type { Decision } from '../model/truth.js';

export interface DecideInput {
  seed: number;
  gateway: GatewayName;
  reference: string;
  /** 0 for the first processing of a key; grows when a lost request is retried. */
  attempt: number;
  method: MethodName;
  bank: string;
  cfg: MethodBehavior;
}

export interface Decided {
  decision: Decision;
  latencyMs: number;
  declineCode?: string;
  errorCode?: string;
  errorHttp?: number;
  /** For a late charge: how long after the request the money moves. */
  lateDelayMs?: number;
}

const DECLINE_CODES = ['insufficient_funds', 'invalid_card', 'risk_block'] as const;
const ERROR_CODES = [
  { http: 502, code: 'gateway_error' },
  { http: 503, code: 'service_unavailable' },
] as const;

/**
 * Decide what really happens to a charge. A pure function of its inputs: the same
 * (seed, gateway, reference, attempt, config) always gives the same answer.
 *
 * One uniform draw `kind` is sliced into mutually exclusive bands (ghost, late, lost), so the
 * probabilities in the config are exactly the probabilities observed.
 */
export function decide(input: DecideInput): Decided {
  const { seed, gateway, reference, method, cfg } = input;
  const k = `${reference}#${String(input.attempt)}`;
  const draw = (purpose: string): number => uniform(seed, gateway, method, k, purpose);

  const latencyMs = Math.max(
    1,
    Math.round(logNormal(cfg.latency.p50Ms, cfg.latency.p99Ms, draw('lat1'), draw('lat2'))),
  );

  if (cfg.outageBanks.includes(input.bank)) {
    return { decision: 'bank_outage', latencyMs, errorHttp: 502, errorCode: 'bank_unavailable' };
  }

  const kind = draw('kind');
  const ghostEnd = cfg.ghostProb;
  const lateEnd = ghostEnd + cfg.lateCompletion.prob;
  const lostEnd = lateEnd + cfg.timeoutProb;

  if (kind < ghostEnd) return { decision: 'ghost', latencyMs };
  if (kind < lateEnd) {
    const { min, max } = cfg.lateCompletion.delayMs;
    return {
      decision: 'late',
      latencyMs,
      lateDelayMs: Math.round(min + draw('late-delay') * (max - min)),
    };
  }
  // Its own draws, so that all other decisions stay as they are when this fault is switched on.
  const changesMind = (share: number): number | null =>
    draw('changes-mind') < share
      ? Math.max(
          1,
          Math.round(
            logNormal(
              cfg.changesMind.delay.p50Ms,
              cfg.changesMind.delay.p99Ms,
              draw('changes-mind-1'),
              draw('changes-mind-2'),
            ),
          ),
        )
      : null;

  if (kind < lostEnd) {
    const lateDelayMs = changesMind(cfg.changesMind.lostProb);
    return lateDelayMs === null
      ? { decision: 'lost', latencyMs }
      : { decision: 'lost_then_charged', latencyMs, lateDelayMs };
  }

  if (draw('outcome') < cfg.successRate) return { decision: 'succeeded', latencyMs };

  if (draw('decline-or-error') < cfg.declineShare) {
    const code =
      DECLINE_CODES[Math.floor(draw('decline-code') * DECLINE_CODES.length)] ?? 'risk_block';
    return { decision: 'declined', latencyMs, declineCode: code };
  }
  const err = ERROR_CODES[Math.floor(draw('error-code') * ERROR_CODES.length)] ?? ERROR_CODES[0];
  const error = { latencyMs, errorCode: err.code, errorHttp: err.http };
  const lateDelayMs = changesMind(cfg.changesMind.refusedProb);
  return lateDelayMs === null
    ? { decision: 'error', ...error }
    : { decision: 'refused_then_charged', ...error, lateDelayMs };
}
