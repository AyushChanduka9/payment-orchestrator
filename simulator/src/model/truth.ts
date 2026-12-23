import type { GatewayName, MethodName } from './config.js';

export type TrueState = 'succeeded' | 'declined' | 'failed' | 'pending' | 'not_found';
export type Decision =
  | 'succeeded'
  | 'declined'
  | 'error'
  | 'lost'
  | 'ghost'
  | 'late'
  | 'bank_outage'
  | 'refused_then_charged'
  | 'lost_then_charged';
export type ResponseKind = 'succeeded' | 'declined' | 'error' | 'timeout';

export interface WebhookTruth {
  eventId: string;
  type: string;
  dropped: boolean;
  duplicated: boolean;
  plannedDelayMs: number;
  deliveries: { atMs: number; ok: boolean; httpStatus: number | null }[];
}

export interface RefundTruth {
  id: string;
  key: string;
  amountMinor: number;
  atMs: number;
}

/** Ground truth for one charge: what REALLY happened, regardless of what the client was told. */
export interface ChargeRecord {
  gateway: GatewayName;
  key: string;
  reference: string;
  method: MethodName;
  bank: string;
  amountMinor: number;
  currency: string;
  requestHash: string;
  /** How many times this key was processed (a lost request that is retried is a new attempt). */
  attempts: number;
  /** Replays of an already-processed key. */
  replays: number;
  createdAtMs: number;
  configVersion: number;
  trueState: TrueState;
  decision: Decision;
  declineCode?: string;
  errorCode?: string;
  errorHttp?: number;
  /** What the client got on the (latest) processing of this key. */
  responseKind: ResponseKind;
  latencyMs: number;
  feeMinor: number;
  gatewayRef: string;
  completeAtMs?: number;
  completedAtMs?: number;
  refunds: RefundTruth[];
  voidedAtMs?: number;
  /** The idempotency key of the void. */
  voidKey?: string;
  webhooks: WebhookTruth[];
}
