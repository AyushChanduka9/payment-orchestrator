import { describe, expect, it } from 'vitest';
import { quantileUpperBound, summarise } from './drive.js';

describe('summarise', () => {
  it('groups by window and reports first-attempt share and captured rate', () => {
    const w = summarise(
      [
        { atMs: 0, firstGateway: 'alpha', state: 'captured', attempts: 1 },
        { atMs: 29_999, firstGateway: 'beta', state: 'failed', attempts: 1 },
        { atMs: 30_000, firstGateway: 'beta', state: 'captured', attempts: 2 },
      ],
      30,
    );
    expect(w).toEqual([
      { fromSec: 0, payments: 2, share: { alpha: 0.5, beta: 0.5, gamma: 0 }, capturedRate: 0.5 },
      { fromSec: 30, payments: 1, share: { alpha: 0, beta: 1, gamma: 0 }, capturedRate: 1 },
    ]);
  });
});

describe('quantileUpperBound', () => {
  const metrics = [
    '# HELP x',
    'x_seconds_bucket{le="0.001"} 90',
    'x_seconds_bucket{le="0.005"} 99',
    'x_seconds_bucket{le="+Inf"} 100',
    'x_seconds_count 100',
  ].join('\n');

  it('returns the bucket bound that covers the quantile', () => {
    expect(quantileUpperBound(metrics, 'x_seconds', 0.5)).toBe(0.001);
    expect(quantileUpperBound(metrics, 'x_seconds', 0.99)).toBe(0.005);
    expect(quantileUpperBound(metrics, 'x_seconds', 0.995)).toBe(Infinity);
  });

  it('returns null without samples', () => {
    expect(quantileUpperBound('', 'x_seconds', 0.99)).toBeNull();
  });
});
