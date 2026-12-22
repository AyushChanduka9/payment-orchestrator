import type { Gateway } from './series';

export type Breaker = 'closed' | 'half_open' | 'open';

export interface GatewayRow {
  gateway: Gateway;
  method: string;
  enabled: boolean;
  priority: number;
  fee_bps: number;
  fee_fixed_minor: number;
  breaker: Breaker;
  successes: number;
  faults: number;
  success_rate: number | null;
  banks: { bank: string; successes: number; faults: number; success_rate: number | null }[];
}

export interface RoutingStats {
  strategy: string;
  stats_available: boolean;
  gateways: GatewayRow[];
}

export interface Drive {
  phase: 'idle' | 'sending' | 'settling' | 'done';
  scenario: string | null;
  startedAtMs: number | null;
  durationSec: number | null;
  sent: number;
  errors: number;
  refunds: number;
  problems: string[];
  timeline: { atSec: number; gateway: string; change: string }[];
}

export interface PaymentRow {
  id: string;
  state: string;
  amount_minor: number;
  currency: string;
  method: string;
  customer_ref: string | null;
  created_at: string;
  attempts: number;
  gateway: string | null;
}

export interface Candidate {
  gateway: string;
  priority: number;
  excluded: string | null;
  level: string | null;
  successes: number;
  faults: number;
  success_rate: number | null;
  sampled_rate: number | null;
  fee_minor: number;
  score: number | null;
}

export interface Story {
  payment: {
    id: string;
    state: string;
    amount_minor: number;
    currency: string;
    method: string;
    customer_ref: string | null;
    failure_reason: string | null;
    created_at: string;
    attempts: {
      id: string;
      gateway: string;
      attempt_no: number;
      state: string;
      gateway_ref: string | null;
      failure_code: string | null;
    }[];
  };
  decisions: {
    attempt_id: string;
    attempt_no: number;
    attempt_state: string;
    attempt_was_unknown: boolean;
    gateway: string;
    strategy: string;
    reason: string;
    exploration: boolean;
    stats_available: boolean;
    candidates: Candidate[];
    decided_at: string;
  }[];
  timeline: { event: string; at: string }[];
  webhooks: { gateway: string; event_type: string; result: string | null; received_at: string }[];
  ledger: {
    event: string;
    account: string;
    side: string;
    amount_minor: number;
    currency: string;
    created_at: string;
  }[];
  reversals: {
    id: string;
    attempt_id: string;
    gateway: string;
    reason: string;
    state: string;
    amount_minor: number;
  }[];
  trace_id: string | null;
}

export interface Exceptions {
  needs_review: {
    kind: string;
    payment_id: string;
    amount_minor: number;
    currency: string;
    detail: string | null;
    since: string;
  }[];
  unexpected_charges: {
    payment_id: string;
    attempt_id: string;
    gateway: string;
    reason: string;
    state: string;
    amount_minor: number;
    currency: string;
    created_at: string;
  }[];
  reconciliation: {
    gateway: string;
    settlement_date: string;
    exception_type: string;
    subject: string;
    payment_id: string | null;
    details: string | null;
    first_seen_at: string;
  }[];
}
