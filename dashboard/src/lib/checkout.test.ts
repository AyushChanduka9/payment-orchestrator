import { describe, expect, it } from 'vitest';
import { customerSees, isOver, steps, truthLine, type Charge } from './checkout';
import type { Story } from './types';

type Try = [gateway: string, state: string, wasUnknown?: boolean];

function story(state: string, tries: Try[], reversal?: string): Story {
  const at = '2026-12-22T10:00:00Z';
  return {
    payment: {
      id: 'p',
      state,
      amount_minor: 49_900,
      currency: 'INR',
      method: 'card',
      customer_ref: 'shop-x',
      failure_reason: null,
      created_at: at,
      attempts: [],
    },
    decisions: tries.map(([gateway, attempt_state, attempt_was_unknown = false], i) => ({
      attempt_id: `a${String(i)}`,
      attempt_no: i + 1,
      attempt_state,
      attempt_was_unknown,
      gateway,
      strategy: 'success_rate',
      reason: '',
      exploration: false,
      stats_available: true,
      candidates: [],
      decided_at: at,
      refusal: null,
    })),
    timeline: [],
    webhooks: [],
    ledger: [],
    reversals:
      reversal === undefined
        ? []
        : [
            {
              id: 'r',
              attempt_id: 'a0',
              gateway: tries[0]?.[0] ?? '',
              reason: 'double_charge',
              state: reversal,
              amount_minor: 49_900,
            },
          ],
    trace_id: null,
  };
}
const texts = (s: Story): string[] => steps(s).map((x) => x.text);
const charge = (gateway: string, kept: number, truth = 'succeeded'): Charge => ({
  gateway,
  told: 'succeeded',
  truth,
  amount_minor: 49_900,
  kept_minor: kept,
});

describe('the engine in plain words', () => {
  it('a normal payment', () => {
    expect(texts(story('captured', [['alpha', 'succeeded']]))).toEqual([
      'The engine picks Alpha',
      'Alpha charged the customer',
    ]);
  });

  it('while there is no answer, says that nothing else is tried', () => {
    const s = steps(story('resolving', [['alpha', 'unknown', true]]));
    expect(s.at(-1)).toMatchObject({ tone: 'warning', text: 'Alpha gave no clear answer' });
    expect(s.at(-1)?.detail).toContain('No other gateway is tried');
  });

  it('fails over only after the gateway confirmed that nothing was charged', () => {
    expect(
      texts(
        story('captured', [
          ['alpha', 'failed', true],
          ['beta', 'succeeded'],
        ]),
      ),
    ).toEqual([
      'The engine picks Alpha',
      'Alpha gave no clear answer',
      'Alpha confirms: not charged',
      'The engine picks Beta',
      'Beta charged the customer',
    ]);
  });

  it('a clear refusal needs no question', () => {
    expect(
      texts(
        story('attempt_pending', [
          ['alpha', 'failed'],
          ['beta', 'pending'],
        ]),
      ),
    ).toEqual([
      'The engine picks Alpha',
      'Alpha refused, nothing charged',
      'The engine picks Beta',
      'Waiting for Beta',
    ]);
  });

  it('finds the charge whose answer was lost', () => {
    const s = steps(story('captured', [['alpha', 'succeeded', true]]));
    expect(s.at(-1)?.text).toBe('Alpha confirms: it did charge');
    expect(s.at(-1)?.detail).toContain('twice');
  });

  it('a declined customer ends the payment', () => {
    expect(texts(story('failed', [['alpha', 'declined']])).at(-1)).toBe(
      "The customer's bank said no",
    );
  });

  it('a late second charge: found, then sent back', () => {
    const tries: Try[] = [
      ['alpha', 'reversed'],
      ['beta', 'succeeded'],
    ];
    // Until the money is back, the attempt itself says "succeeded".
    const open: Try[] = [
      ['alpha', 'succeeded'],
      ['beta', 'succeeded'],
    ];
    expect(texts(story('captured', open, 'pending')).slice(-2)).toEqual([
      'Alpha charged after all',
      'Sending the money of Alpha back',
    ]);
    expect(texts(story('captured', tries, 'done')).slice(-2)).toEqual([
      'Alpha charged after all',
      'The charge of Alpha was sent back',
    ]);
    // The first gateway did refuse at the time, so that line stays.
    expect(texts(story('captured', tries, 'done'))[1]).toBe('Alpha refused, nothing charged');
  });

  it('gives up to a person, never by guessing', () => {
    expect(texts(story('needs_review', [['alpha', 'unknown', true]])).at(-1)).toBe(
      'A person has to look at this one',
    );
  });
});

describe('what the customer sees', () => {
  it.each([
    [null, 'waiting'],
    ['routing', 'waiting'],
    ['attempt_pending', 'waiting'],
    ['resolving', 'checking'],
    ['captured', 'paid'],
    ['failed', 'refused'],
    ['needs_review', 'checking'],
  ])('%s -> %s', (state, expected) => {
    expect(customerSees(state === null ? null : story(state, [])).kind).toBe(expected);
  });
});

describe('the end', () => {
  it('waits for the money to be back', () => {
    const tries: Try[] = [['alpha', 'succeeded']];
    expect(isOver(null)).toBe(false);
    expect(isOver(story('resolving', tries))).toBe(false);
    expect(isOver(story('captured', tries))).toBe(true);
    expect(isOver(story('captured', tries, 'pending'))).toBe(false);
    expect(isOver(story('captured', tries, 'done'))).toBe(true);
  });
});

describe('the truth from the gateways', () => {
  it('counts what the customer really paid', () => {
    expect(truthLine([])).toBeNull();
    expect(truthLine([charge('alpha', 49_900)])).toMatchObject({ tone: 'good', charges: 1 });
    expect(truthLine([charge('alpha', 0, 'not_found')])).toMatchObject({ tone: 'neutral' });
    expect(truthLine([charge('alpha', 49_900), charge('beta', 49_900)])).toMatchObject({
      tone: 'critical',
      charges: 2,
    });
    expect(truthLine([charge('alpha', 0), charge('beta', 49_900)])).toMatchObject({
      tone: 'good',
      charges: 1,
    });
  });

  it('tells why a refusal is not believed yet', () => {
    const waiting = story('resolving', [['alpha', 'unknown', true]]);
    const [first] = waiting.decisions;
    if (first === undefined) throw new Error('no decision');
    first.refusal = {
      kind: 'refused',
      said_no_at: '2026-12-22T10:00:00Z',
      wait_seconds: 30,
      wait_reason: 'too_little_evidence',
      seen_refusals: 12,
      seen_missed: 0,
      risk_bound: 0.22,
      risk_limit: 0.005,
      believed_at: null,
      taken_back: false,
    };
    const step = steps(waiting)[1];
    expect(step?.text).toBe('Alpha says no, but the engine waits before it believes that');
    expect(step?.detail).toContain('only 12 earlier refusals');
  });
});
