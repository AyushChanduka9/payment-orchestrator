import { describe, expect, it } from 'vitest';
import { isSeriesName, range, toPoints } from './series';

describe('toPoints', () => {
  it('makes one row per moment, with gaps where there is no data', () => {
    const answer = {
      data: {
        result: [
          { metric: { gateway: 'beta' }, values: [[12, '0.4']] },
          {
            metric: { gateway: 'alpha' },
            values: [
              [12, '0.6'],
              [10, 'NaN'],
            ],
          },
          { metric: { gateway: 'stranger' }, values: [[10, '1']] },
        ],
      },
    };
    expect(toPoints(answer)).toEqual([
      { t: 10_000, alpha: null, beta: null, gamma: null },
      { t: 12_000, alpha: 0.6, beta: 0.4, gamma: null },
    ]);
  });

  it('is empty when Prometheus has nothing', () => {
    expect(toPoints({ data: { result: [] } })).toEqual([]);
    expect(toPoints({})).toEqual([]);
  });
});

describe('range', () => {
  it('keeps the step fine for a demo and coarse for an hour', () => {
    expect(range(1000, 1300)?.step).toBe(2);
    expect(range(0, 3600)?.step).toBe(18);
  });

  it('keeps old points in place between refreshes', () => {
    const a = range(1000, 1301);
    const b = range(1000, 1303);
    expect(a?.start).toBe(b?.start);
    expect((a?.end ?? 1) % 2).toBe(0);
  });

  it('answers for a run that has only just begun', () => {
    expect(range(200, 200)).toEqual({ start: 200, end: 200, step: 2 });
    expect(range(201, 200)).toEqual({ start: 200, end: 200, step: 2 });
  });

  it('never asks for more than an hour, and refuses nonsense', () => {
    const r = range(0, 1_000_000);
    expect((r?.end ?? 0) - (r?.start ?? 0)).toBeLessThanOrEqual(3600);
    expect(range(NaN, 100)).toBeNull();
    expect(range(1, NaN)).toBeNull();
  });
});

it('only known series can be asked for', () => {
  expect(isSeriesName('share')).toBe(true);
  expect(isSeriesName('up')).toBe(false);
  expect(isSeriesName('constructor')).toBe(false);
});
