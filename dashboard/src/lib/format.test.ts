import { describe, expect, it } from 'vitest';
import { money, percent, time, words } from './format';

describe('format', () => {
  it('turns minor units into money', () => {
    expect(money(53941, 'INR')).toBe('₹539.41');
    expect(money(5, 'INR')).toBe('₹0.05');
  });

  it('never shows unknown as 0%', () => {
    expect(percent(null)).toBe('no data');
    expect(percent(0)).toBe('0.0%');
    expect(percent(0.917)).toBe('91.7%');
    expect(percent(1)).toBe('100%');
  });

  it('shows the whole time, with milliseconds only when asked', () => {
    expect(time('2026-01-01T00:00:01.250Z')).toMatch(/^\d\d:\d\d:01$/);
    expect(time('2026-01-01T00:00:01.250Z', true)).toMatch(/^\d\d:\d\d:01\.250$/);
  });

  it('makes codes readable', () => {
    expect(words('half_open')).toBe('half open');
  });
});
