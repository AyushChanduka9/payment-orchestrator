export interface FeeSchedule {
  bps: number; // percentage in basis points (100 bps = 1%)
  fixedMinor: number;
}

/** Fee = round-half-up(amount * bps / 10000) + fixed. Integer maths only; money is never a float. */
export function feeMinor(amountMinor: number, fees: FeeSchedule): number {
  return Math.floor((amountMinor * fees.bps + 5000) / 10000) + fees.fixedMinor;
}
