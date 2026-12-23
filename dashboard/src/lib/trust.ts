import type { Refusal, Trust } from './types';

const n = (x: number): string => x.toLocaleString('en-IN');

/** 0.005 becomes "1 in 200". Rounded towards more risk, never less. */
export function oneIn(share: number): string {
  return share >= 1 ? 'any share' : `1 in ${n(Math.max(1, Math.floor(1 / share + 1e-9)))}`;
}

/** Why the engine waited, or did not, after this gateway said "not charged". */
export function whyWait(r: Refusal): string {
  const waited =
    r.wait_seconds === 0
      ? 'It was believed at once'
      : r.believed_at === null && !r.taken_back
        ? `It has to stand for ${String(r.wait_seconds)} s before it is believed`
        : `It had to stand for ${String(r.wait_seconds)} s before it could be believed`;
  switch (r.wait_reason) {
    case 'proven':
      return r.wait_seconds === 0
        ? `${waited}: of ${n(r.seen_refusals)} earlier refusals, ${n(r.seen_missed)} became a charge.`
        : `${waited}: of ${n(r.seen_refusals)} earlier refusals, ${n(r.seen_missed)} became a charge later than that.`;
    case 'too_little_evidence':
      return `${waited}: ${r.seen_refusals === 0 ? 'no' : `only ${n(r.seen_refusals)}`} earlier refusals are known, too few to promise ${oneIn(r.risk_limit)}.`;
    case 'too_risky':
      return `${waited}: ${n(r.seen_missed)} of ${n(r.seen_refusals)} earlier refusals became a charge even later.`;
    default:
      return `${waited}, the same as for every gateway.`;
  }
}

/** One gateway's verdict for the health screen. */
export function verdict(g: Trust['gateways'][number], limit: number): string {
  switch (g.reason) {
    case 'proven':
      return g.learned_wait_seconds === 0
        ? 'Can be believed at once'
        : `Can be believed after ${String(g.learned_wait_seconds)} s`;
    case 'too_risky':
      return `Not safe even after ${String(g.learned_wait_seconds)} s`;
    default:
      return `Too few refusals to promise ${oneIn(limit)}`;
  }
}
