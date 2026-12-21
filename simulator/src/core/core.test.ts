import { describe, expect, it } from 'vitest';
import { canonicalJson, hashBody } from './canonical.js';
import { VirtualClock } from './clock.js';
import { deepMerge } from './merge.js';
import { feeMinor } from './money.js';
import { TokenBucket } from './ratelimit.js';
import { logNormal, mulberry32, uniform } from './rng.js';

describe('uniform (order-independent randomness)', () => {
  it('depends only on its inputs', () => {
    const a = uniform(42, 'alpha', 'ord-1', 'kind');
    uniform(42, 'beta', 'ord-2', 'kind'); // unrelated draws in between change nothing
    uniform(7, 'alpha', 'ord-1', 'kind');
    expect(uniform(42, 'alpha', 'ord-1', 'kind')).toBe(a);
  });

  it('changes with any input', () => {
    const base = uniform(42, 'alpha', 'ord-1', 'kind');
    expect(uniform(43, 'alpha', 'ord-1', 'kind')).not.toBe(base);
    expect(uniform(42, 'beta', 'ord-1', 'kind')).not.toBe(base);
    expect(uniform(42, 'alpha', 'ord-2', 'kind')).not.toBe(base);
    expect(uniform(42, 'alpha', 'ord-1', 'other')).not.toBe(base);
  });

  it('is uniform on [0, 1)', () => {
    const n = 20000;
    let sum = 0;
    let below = 0;
    for (let i = 0; i < n; i++) {
      const u = uniform(1, 'x', i);
      expect(u).toBeGreaterThanOrEqual(0);
      expect(u).toBeLessThan(1);
      sum += u;
      if (u < 0.1) below++;
    }
    expect(sum / n).toBeGreaterThan(0.49);
    expect(sum / n).toBeLessThan(0.51);
    expect(below / n).toBeGreaterThan(0.09);
    expect(below / n).toBeLessThan(0.11);
  });
});

describe('logNormal', () => {
  it('reproduces the configured p50 and p99', () => {
    const p50 = 300;
    const p99 = 1500;
    const samples = Array.from({ length: 50000 }, (_, i) =>
      logNormal(p50, p99, uniform(1, 'lat1', i), uniform(1, 'lat2', i)),
    ).sort((a, b) => a - b);
    const at = (q: number): number => samples[Math.floor(q * samples.length)] ?? NaN;
    expect(Math.abs(at(0.5) - p50) / p50).toBeLessThan(0.05);
    expect(Math.abs(at(0.99) - p99) / p99).toBeLessThan(0.1);
  });
});

describe('mulberry32', () => {
  it('repeats for the same seed and differs for another', () => {
    const a = mulberry32(5);
    const b = mulberry32(5);
    const c = mulberry32(6);
    const first = [a(), a(), a()];
    expect([b(), b(), b()]).toEqual(first);
    expect([c(), c(), c()]).not.toEqual(first);
  });
});

describe('feeMinor (integer, round half up)', () => {
  it.each([
    [10000, { bps: 200, fixedMinor: 200 }, 400],
    [333, { bps: 150, fixedMinor: 0 }, 5], // 4.995 rounds up
    [100, { bps: 25, fixedMinor: 0 }, 0], // 0.25 rounds down
    [200, { bps: 25, fixedMinor: 0 }, 1], // 0.5 rounds up
    [50000, { bps: 0, fixedMinor: 300 }, 300],
  ])('amount %i with %j => %i', (amount, fees, expected) => {
    expect(feeMinor(amount, fees)).toBe(expected);
  });
});

describe('VirtualClock', () => {
  it('runs tasks in time order, ties in insertion order, including nested tasks', () => {
    const clock = new VirtualClock(1000);
    const log: string[] = [];
    clock.schedule(50, () => log.push('b'));
    clock.schedule(10, () => {
      log.push('a');
      clock.schedule(5, () => log.push('a2'));
    });
    clock.schedule(50, () => log.push('c'));
    clock.runUntil(1100);
    expect(log).toEqual(['a', 'a2', 'b', 'c']);
    expect(clock.nowMs()).toBe(1100);
  });

  it('does not run tasks after the target time, and can cancel', () => {
    const clock = new VirtualClock(0);
    const log: number[] = [];
    clock.schedule(10, () => log.push(10));
    const cancel = clock.schedule(20, () => log.push(20));
    clock.schedule(30, () => log.push(30));
    cancel();
    clock.runUntil(25);
    expect(log).toEqual([10]);
    clock.runAll();
    expect(log).toEqual([10, 30]);
  });

  it('orders many tasks correctly', () => {
    const clock = new VirtualClock(0);
    const seen: number[] = [];
    const delays = Array.from({ length: 500 }, (_, i) => (i * 7919) % 1000);
    for (const d of delays) clock.schedule(d, () => seen.push(d));
    clock.runAll();
    expect(seen).toEqual([...delays].sort((a, b) => a - b));
  });
});

describe('TokenBucket', () => {
  it('allows a burst, then refills at the configured rate', () => {
    const clock = new VirtualClock(0);
    const bucket = new TokenBucket(10, 3, clock);
    expect([1, 2, 3, 4].map(() => bucket.tryTake())).toEqual([true, true, true, false]);
    clock.runUntil(100); // 0.1 s => 1 token
    expect(bucket.tryTake()).toBe(true);
    expect(bucket.tryTake()).toBe(false);
  });
});

describe('canonical JSON and merge', () => {
  it('is independent of key order and drops undefined', () => {
    expect(canonicalJson({ b: 1, a: { d: 2, c: undefined } })).toBe('{"a":{"d":2},"b":1}');
    expect(hashBody({ a: 1, b: 2 })).toBe(hashBody({ b: 2, a: 1 }));
    expect(hashBody({ a: 1 })).not.toBe(hashBody({ a: 2 }));
  });

  it('deep-merges objects, replacing arrays and nulls', () => {
    expect(deepMerge({ a: { b: 1, c: 2 }, l: [1, 2] }, { a: { b: 9 }, l: [3] })).toEqual({
      a: { b: 9, c: 2 },
      l: [3],
    });
    expect(deepMerge({ r: { rps: 1 } }, { r: null })).toEqual({ r: null });
  });
});
