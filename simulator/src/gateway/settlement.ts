import { z } from 'zod';
import { uniform } from '../core/rng.js';
import type { ChargeRecord } from '../model/truth.js';

export interface SettlementRow {
  charge_id: string;
  /** For refunds and voids: the idempotency key the client sent, so each can be told apart. */
  reversal_id: string;
  reference: string;
  gateway_ref: string;
  type: 'charge' | 'refund' | 'void';
  amount_minor: number;
  fee_minor: number;
  currency: string;
  method: string;
  status: string;
  occurred_at: string;
}

const COLUMNS = [
  'charge_id',
  'reversal_id',
  'reference',
  'gateway_ref',
  'type',
  'amount_minor',
  'fee_minor',
  'currency',
  'method',
  'status',
  'occurred_at',
] as const satisfies readonly (keyof SettlementRow)[];

function csv(field: string | number): string {
  const s = String(field);
  return /[",\n]/.test(s) ? `"${s.replaceAll('"', '""')}"` : s;
}

/**
 * The gateway's end-of-day report: what IT believes it captured, refunded and voided on `date`
 * (UTC). It includes ghost and late successes, which is why it is the last safety net for the
 * engine's reconciliation.
 */
export function settlementRows(records: Iterable<ChargeRecord>, date: string): SettlementRow[] {
  const rows: SettlementRow[] = [];
  for (const r of records) {
    const add = (
      type: SettlementRow['type'],
      atMs: number | undefined,
      amount: number,
      fee: number,
      status: string,
      reversalId = '',
    ): void => {
      if (atMs === undefined) return;
      const occurredAt = new Date(atMs).toISOString();
      if (occurredAt.slice(0, 10) !== date) return;
      rows.push({
        charge_id: r.key,
        reversal_id: reversalId,
        reference: r.reference,
        gateway_ref: r.gatewayRef,
        type,
        amount_minor: amount,
        fee_minor: fee,
        currency: r.currency,
        method: r.method,
        status,
        occurred_at: occurredAt,
      });
    };
    if (r.trueState !== 'succeeded') continue;
    add('charge', r.completedAtMs, r.amountMinor, r.feeMinor, 'succeeded');
    for (const rf of r.refunds) add('refund', rf.atMs, rf.amountMinor, 0, 'succeeded', rf.key);
    add('void', r.voidedAtMs, r.amountMinor, 0, 'voided', r.voidKey);
  }
  const id = (r: SettlementRow): string => r.charge_id + r.reversal_id;
  return rows.sort((a, b) =>
    a.occurred_at !== b.occurred_at
      ? a.occurred_at < b.occurred_at
        ? -1
        : 1
      : id(a) < id(b)
        ? -1
        : 1,
  );
}

export function settlementCsv(rows: readonly SettlementRow[]): string {
  const lines = rows.map((r) => COLUMNS.map((c) => csv(r[c])).join(','));
  return [COLUMNS.join(','), ...lines].join('\n') + '\n';
}

const count = z.number().int().min(0).max(1000).default(0);

/**
 * Mistakes to put in the report. They change the FILE only, never the ground truth: the point is to
 * check that reconciliation notices a report that disagrees with reality.
 */
export const settlementFaultsSchema = z.strictObject({
  dropCharges: count,
  alterAmounts: count,
  alterFees: count,
  failCharges: count,
  phantomCharges: count,
});
export type SettlementFaults = z.infer<typeof settlementFaultsSchema>;
export const NO_FAULTS: SettlementFaults = settlementFaultsSchema.parse({});

export interface InjectedFault {
  fault: keyof SettlementFaults;
  charge_id: string;
}

/** Applies the faults to different charges, picked by seed so that a run can be repeated. */
export function injectFaults(
  rows: readonly SettlementRow[],
  faults: SettlementFaults,
  seed: number,
): { rows: SettlementRow[]; injected: InjectedFault[] } {
  // Only charges without a refund or void, so each fault produces exactly one difference.
  const reversed = new Set(rows.filter((r) => r.type !== 'charge').map((r) => r.charge_id));
  const targets = rows
    .filter((r) => r.type === 'charge' && !reversed.has(r.charge_id))
    .map((r) => ({ id: r.charge_id, rank: uniform(seed, 'settlement-fault', r.charge_id) }))
    .sort((a, b) => a.rank - b.rank)
    .map((t) => t.id);
  const chosen = new Map<string, keyof SettlementFaults>();
  for (const fault of ['dropCharges', 'alterAmounts', 'alterFees', 'failCharges'] as const) {
    for (const id of targets.splice(0, faults[fault])) chosen.set(id, fault);
  }

  const out: SettlementRow[] = [];
  for (const r of rows) {
    const fault = r.type === 'charge' ? chosen.get(r.charge_id) : undefined;
    if (fault === 'dropCharges') continue;
    if (fault === 'alterAmounts') out.push({ ...r, amount_minor: r.amount_minor + 100 });
    else if (fault === 'alterFees') out.push({ ...r, fee_minor: r.fee_minor + 1 });
    else if (fault === 'failCharges') out.push({ ...r, status: 'failed' });
    else out.push(r);
  }
  const injected = [...chosen].map(([charge_id, fault]) => ({ fault, charge_id }));
  const template = rows.find((r) => r.type === 'charge');
  for (let i = 0; template !== undefined && i < faults.phantomCharges; i++) {
    const charge_id = `phantom-${String(i + 1)}`;
    out.push({ ...template, charge_id, reference: charge_id, gateway_ref: charge_id });
    injected.push({ fault: 'phantomCharges', charge_id });
  }
  return { rows: out, injected };
}
