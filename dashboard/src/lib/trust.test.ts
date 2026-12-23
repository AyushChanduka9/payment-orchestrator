import { describe, expect, it } from 'vitest';
import { oneIn, verdict, whyWait } from './trust';
import type { Refusal } from './types';

const base: Refusal = {
  kind: 'refused',
  said_no_at: '2026-12-23T10:00:00Z',
  wait_seconds: 5,
  wait_reason: 'proven',
  seen_refusals: 1200,
  seen_missed: 0,
  risk_bound: 0.0025,
  risk_limit: 0.005,
  believed_at: '2026-12-23T10:00:05Z',
  taken_back: false,
};

describe('trust in words', () => {
  it('turns a share into "1 in n", never sounding safer than it is', () => {
    expect(oneIn(0.005)).toBe('1 in 200');
    expect(oneIn(0.0067)).toBe('1 in 149');
    expect(oneIn(1)).toBe('any share');
  });

  it('gives the evidence behind every wait', () => {
    expect(whyWait(base)).toBe(
      'It had to stand for 5 s before it could be believed: of 1,200 earlier refusals, 0 became a charge later than that.',
    );
    expect(whyWait({ ...base, wait_seconds: 0 })).toContain('believed at once');
    expect(whyWait({ ...base, wait_reason: 'too_little_evidence', seen_refusals: 12 })).toContain(
      'only 12 earlier refusals are known, too few to promise 1 in 200',
    );
    expect(whyWait({ ...base, wait_reason: 'too_little_evidence', seen_refusals: 0 })).toContain(
      'no earlier refusals are known',
    );
    expect(whyWait({ ...base, wait_reason: 'too_risky', seen_missed: 30 })).toContain(
      '30 of 1,200 earlier refusals became a charge even later',
    );
    expect(whyWait({ ...base, wait_reason: 'fixed' })).toContain('the same as for every gateway');
  });

  it('says while it is waiting that it is waiting', () => {
    expect(whyWait({ ...base, believed_at: null })).toContain('It has to stand');
  });

  it('sums up a gateway', () => {
    const g = {
      gateway: 'alpha' as const,
      kind: 'refused',
      refusals: 700,
      taken_back: 0,
      learned_wait_seconds: 0,
      reason: 'proven',
      missed_after_wait: 0,
      risk_bound: 0.004,
    };
    expect(verdict(g, 0.005)).toBe('Can be believed at once');
    expect(verdict({ ...g, learned_wait_seconds: 10 }, 0.005)).toBe('Can be believed after 10 s');
    expect(verdict({ ...g, reason: 'too_risky', learned_wait_seconds: 30 }, 0.005)).toBe(
      'Not safe even after 30 s',
    );
    expect(verdict({ ...g, reason: 'too_little_evidence' }, 0.005)).toContain('1 in 200');
  });
});
