import type { ChargeRecord } from '../model/truth.js';

const HEADER =
  'charge_id,reference,gateway_ref,type,amount_minor,fee_minor,currency,method,status,occurred_at';

function csv(field: string | number): string {
  const s = String(field);
  return /[",\n]/.test(s) ? `"${s.replaceAll('"', '""')}"` : s;
}

const day = (ms: number): string => new Date(ms).toISOString().slice(0, 10);

/**
 * The gateway's end-of-day report: what IT believes it captured, refunded and voided on `date`
 * (UTC). It includes ghost and late successes, which is why it is the last safety net for the
 * engine's reconciliation.
 */
export function settlementCsv(records: Iterable<ChargeRecord>, date: string): string {
  const rows: { at: number; id: string; line: string }[] = [];
  for (const r of records) {
    if (
      r.trueState === 'succeeded' &&
      r.completedAtMs !== undefined &&
      day(r.completedAtMs) === date
    ) {
      rows.push({
        at: r.completedAtMs,
        id: r.key,
        line: [
          r.key,
          r.reference,
          r.gatewayRef,
          'charge',
          r.amountMinor,
          r.feeMinor,
          r.currency,
          r.method,
          'succeeded',
          new Date(r.completedAtMs).toISOString(),
        ]
          .map(csv)
          .join(','),
      });
    }
    for (const rf of r.refunds) {
      if (day(rf.atMs) === date) {
        rows.push({
          at: rf.atMs,
          id: rf.id,
          line: [
            r.key,
            r.reference,
            r.gatewayRef,
            'refund',
            rf.amountMinor,
            0,
            r.currency,
            r.method,
            'succeeded',
            new Date(rf.atMs).toISOString(),
          ]
            .map(csv)
            .join(','),
        });
      }
    }
    if (r.voidedAtMs !== undefined && day(r.voidedAtMs) === date) {
      rows.push({
        at: r.voidedAtMs,
        id: r.key,
        line: [
          r.key,
          r.reference,
          r.gatewayRef,
          'void',
          r.amountMinor,
          0,
          r.currency,
          r.method,
          'voided',
          new Date(r.voidedAtMs).toISOString(),
        ]
          .map(csv)
          .join(','),
      });
    }
  }
  rows.sort((a, b) => a.at - b.at || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0));
  return [HEADER, ...rows.map((r) => r.line)].join('\n') + '\n';
}
