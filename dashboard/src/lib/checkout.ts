import { whyWait } from './trust';
import type { Refusal, Story } from './types';

export type Tone = 'good' | 'warning' | 'critical' | 'neutral';

export interface Step {
  tone: Tone;
  text: string;
  detail?: string;
}

/** One real charge, from the simulator's own records. */
export interface Charge {
  gateway: string;
  /** What the engine got as an answer. */
  told: string;
  /** What really happened. */
  truth: string;
  amount_minor: number;
  /** What the gateway still has after voids and refunds. */
  kept_minor: number;
}

/** The answer of GET /api/checkout/{key}. */
export interface Checkout {
  story: Story | null;
  charges: Charge[];
}

const title = (name: string): string => name.charAt(0).toUpperCase() + name.slice(1);

/** What the engine did, in order, for somebody who knows nothing about payments. */
export function steps(story: Story): Step[] {
  const out: Step[] = [];
  for (const d of story.decisions) {
    const g = title(d.gateway);
    out.push({ tone: 'neutral', text: `The engine picks ${g}` });
    const doubted = d.refusal != null && d.refusal.wait_seconds > 0;
    if (doubted) {
      out.push({
        tone: 'warning',
        text: `${g} says no, but the engine waits before it believes that`,
        detail: whyWait(d.refusal as Refusal),
      });
    } else if (d.attempt_was_unknown || d.attempt_state === 'unknown') {
      out.push({
        tone: 'warning',
        text: `${g} gave no clear answer`,
        detail:
          'Did it charge the customer? Nobody knows. No other gateway is tried until that is clear.',
      });
    }
    // A charge that turned up later: at the time, the engine had been told "no".
    const cameLate = story.reversals.some((r) => r.attempt_id === d.attempt_id);
    const step = outcome(g, cameLate ? 'failed' : d.attempt_state, d.attempt_was_unknown);
    if (step !== null) out.push(step);
  }
  for (const r of story.reversals) {
    const g = title(r.gateway);
    out.push({
      tone: 'critical',
      text: `${g} charged after all`,
      detail: 'Its message arrived late. This payment is already paid, so that charge is unwanted.',
    });
    if (r.state === 'done') {
      out.push({
        tone: 'good',
        text: `The charge of ${g} was sent back`,
        detail: 'The first charge we confirmed to the shop stands. Both are in the ledger.',
      });
    } else if (r.state === 'pending') {
      out.push({ tone: 'warning', text: `Sending the money of ${g} back` });
    }
  }
  if (
    story.payment.state === 'needs_review' ||
    story.reversals.some((r) => r.state === 'needs_review')
  ) {
    out.push({
      tone: 'critical',
      text: 'A person has to look at this one',
      detail: 'The gateway gave no clear answer in time. The engine does not guess with money.',
    });
  }
  return out;
}

function outcome(g: string, state: string, wasUnknown: boolean): Step | null {
  switch (state) {
    case 'pending':
      return { tone: 'neutral', text: `Waiting for ${g}` };
    case 'succeeded':
      return wasUnknown
        ? {
            tone: 'good',
            text: `${g} confirms: it did charge`,
            detail:
              'Trying another gateway instead of asking would have charged the customer twice.',
          }
        : { tone: 'good', text: `${g} charged the customer` };
    case 'failed':
      return wasUnknown
        ? {
            tone: 'neutral',
            text: `${g} confirms: not charged`,
            detail: 'Only now is it safe to try another gateway.',
          }
        : { tone: 'neutral', text: `${g} refused, nothing charged` };
    case 'declined':
      return {
        tone: 'critical',
        text: "The customer's bank said no",
        detail: 'Another gateway would get the same answer, so the engine stops.',
      };
    default:
      return null;
  }
}

/** The shop's side: it knows only the state of the payment. */
export function customerSees(story: Story | null): {
  kind: 'waiting' | 'checking' | 'paid' | 'refused';
  text: string;
} {
  switch (story?.payment.state) {
    case 'captured':
    case 'refunded':
      return { kind: 'paid', text: 'Paid. Thank you!' };
    case 'failed':
      return { kind: 'refused', text: 'Payment refused. You were not charged.' };
    case 'resolving':
    case 'needs_review':
      return { kind: 'checking', text: 'Checking your payment. Please do not pay again.' };
    default:
      return { kind: 'waiting', text: 'Paying' };
  }
}

/** Nothing more will happen. (`test_double` may still get its late charge after this.) */
export function isOver(story: Story | null): boolean {
  if (story === null) return false;
  return (
    ['captured', 'failed', 'needs_review', 'refunded'].includes(story.payment.state) &&
    story.reversals.every((r) => r.state !== 'pending')
  );
}

/** How often the customer has really paid right now. Null: the gateways know nothing yet. */
export function truthLine(
  charges: Charge[],
): { tone: Tone; charges: number; paid_minor: number } | null {
  if (charges.length === 0) return null;
  const kept = charges.filter((c) => c.kept_minor > 0);
  return {
    tone: kept.length > 1 ? 'critical' : kept.length === 1 ? 'good' : 'neutral',
    charges: kept.length,
    paid_minor: kept.reduce((sum, c) => sum + c.kept_minor, 0),
  };
}
