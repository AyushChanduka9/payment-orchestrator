import { describe, expect, it } from 'vitest';
import { parseOrder, paymentRequest } from './shop';

const key = '0b9f3c52-7a53-4f0e-9d57-2f1f4c1b8a11';
const order = { key, card: 'ghost', method: 'card' };

describe('an order from the browser', () => {
  it('names a test card and a method, and nothing else', () => {
    expect(parseOrder(order)).toEqual(order);
    for (const bad of [
      null,
      'x',
      {},
      { ...order, key: 'short' },
      { ...order, key: `${key}/../x` },
      { ...order, card: '4111111111111111' },
      { ...order, method: 'cash' },
      { ...order, amount_minor: 1 },
    ]) {
      expect(parseOrder(bad), JSON.stringify(bad)).toBeNull();
    }
  });

  it('gets its price from the server', () => {
    expect(paymentRequest({ key, card: 'ghost', method: 'card' })).toEqual({
      amount_minor: 49_900,
      currency: 'INR',
      method: 'card',
      instrument: 'test_ghost',
      customer_ref: `shop-${key}`,
    });
    expect(paymentRequest({ key, card: 'ok', method: 'upi' })).toMatchObject({
      instrument: 'test_ok@arkb',
    });
  });
});
