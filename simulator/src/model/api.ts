import { z } from 'zod';
import { GATEWAYS, METHODS } from './config.js';

export const gatewayParam = z.enum(GATEWAYS);

export const chargeRequestSchema = z.strictObject({
  amount_minor: z.number().int().min(1).max(100_000_000_000),
  currency: z.string().length(3),
  method: z.enum(METHODS),
  /** Card BIN (digits), UPI handle (name@bank) or netbanking bank code. */
  instrument: z.string().min(1).max(64),
  /** Merchant order reference. Outcomes are derived from (seed, gateway, reference). */
  reference: z.string().min(1).max(64).optional(),
});
export type ChargeRequest = z.infer<typeof chargeRequestSchema>;

export const refundRequestSchema = z.strictObject({
  charge_id: z.string().min(1).max(128),
  amount_minor: z.number().int().min(1),
});
export type RefundRequest = z.infer<typeof refundRequestSchema>;

export const voidRequestSchema = z.strictObject({ charge_id: z.string().min(1).max(128) });
export type VoidRequest = z.infer<typeof voidRequestSchema>;

/** Same error shape as the engine's public API. */
export function errorBody(
  code: string,
  message: string,
  details?: unknown,
): Record<string, unknown> {
  return { error: { code, message, details: details ?? null } };
}

/** The bank (UPI/netbanking) or card network an instrument belongs to; the routing "bucket". */
export function bankOf(method: (typeof METHODS)[number], instrument: string): string {
  if (method === 'card') {
    const first = instrument.charAt(0);
    return first === '5' || first === '6' ? 'vertex' : 'nimbus';
  }
  if (method === 'upi') {
    const at = instrument.lastIndexOf('@');
    return (at >= 0 ? instrument.slice(at + 1) : instrument).toUpperCase();
  }
  return instrument.toUpperCase();
}
