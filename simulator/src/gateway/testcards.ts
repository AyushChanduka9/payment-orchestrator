import type { Decided } from './decide.js';

/** Instruments whose outcome is fixed, like the test cards of real providers (D-076). */
export const TEST_CASES = ['ok', 'declined', 'down', 'lost', 'ghost', 'double'] as const;
export type TestCase = (typeof TEST_CASES)[number];

/** How long after its refusal `test_double` charges: later than a normal failover takes. */
export const DOUBLE_DELAY_MS = 6000;

/** A test payment is over well before this: 3 s timeout, 5 s until "not found" counts, one retry. */
export const TEST_SETTLE_MS = 30_000;

/** `test_lost`, or `test_lost@arkb` for UPI. */
export function testCase(instrument: string): TestCase | null {
  const name = /^test_([a-z]+)(@[a-z]+)?$/.exec(instrument)?.[1];
  return TEST_CASES.find((c) => c === name) ?? null;
}

/**
 * Replaces chance. The fault belongs to the first gateway that sees the payment, whichever the
 * engine picks: a fault tied to one gateway would do nothing as soon as routing avoids it.
 */
export function testDecision(test: TestCase, first: boolean, latencyMs: number): Decided {
  if (test === 'declined') {
    return { decision: 'declined', latencyMs, declineCode: 'insufficient_funds' };
  }
  if (test === 'ok' || !first) return { decision: 'succeeded', latencyMs };
  switch (test) {
    case 'down':
      return { decision: 'error', latencyMs, errorCode: 'service_unavailable', errorHttp: 503 };
    case 'lost':
      return { decision: 'lost', latencyMs };
    case 'ghost':
      return { decision: 'ghost', latencyMs };
    case 'double':
      // A 429 is a clear refusal: the engine may fail over at once.
      return {
        decision: 'refused_then_charged',
        latencyMs,
        errorCode: 'rate_limited',
        errorHttp: 429,
        lateDelayMs: DOUBLE_DELAY_MS,
      };
  }
}
