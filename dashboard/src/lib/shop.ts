/** What the pretend shop sells. The server uses this price; the browser only shows it. */
export const ITEM = { name: 'Filter coffee starter kit', price_minor: 49_900, currency: 'INR' };

export const METHODS = ['card', 'upi'] as const;
export type Method = (typeof METHODS)[number];

/** The simulator's test cards (D-076), in the words of the checkout page. */
export const TEST_CARDS = [
  {
    id: 'ok',
    name: 'Everything works',
    what: 'The gateway charges and says so.',
    expect: 'One gateway, one charge.',
  },
  {
    id: 'down',
    name: 'The gateway is broken',
    what: 'It answers with an error. Nothing was charged.',
    expect: 'Another gateway takes over.',
  },
  {
    id: 'lost',
    name: 'The request gets lost',
    what: 'No answer at all. Nothing was charged, but nobody knows that yet.',
    expect: 'The engine asks first and only then tries another gateway.',
  },
  {
    id: 'ghost',
    name: 'Charged, but the answer gets lost',
    what: 'The money is taken and the shop never hears about it.',
    expect: 'The engine finds the charge. A second try would have charged twice.',
  },
  {
    id: 'double',
    name: 'The gateway says no, then charges anyway',
    what: 'It refuses, another gateway takes over, and then the first one charges too.',
    expect: 'Two real charges. One is found and sent back.',
  },
  {
    id: 'declined',
    name: 'Not enough money',
    what: "The customer's bank refuses.",
    expect: 'The engine stops. Another gateway would get the same answer.',
  },
] as const;
export type TestCard = (typeof TEST_CARDS)[number]['id'];

export interface Order {
  key: string;
  card: TestCard;
  method: Method;
}

export const isKey = (value: unknown): value is string =>
  typeof value === 'string' &&
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(value);

/** Checks what the browser sent. Anything unexpected, such as a price, is refused. */
export function parseOrder(body: unknown): Order | null {
  if (typeof body !== 'object' || body === null) return null;
  const { key, card, method, ...rest } = body as Record<string, unknown>;
  const known = TEST_CARDS.find((c) => c.id === card);
  const by = METHODS.find((m) => m === method);
  if (!isKey(key) || known === undefined || by === undefined) return null;
  return Object.keys(rest).length === 0 ? { key, card: known.id, method: by } : null;
}

export const reference = (key: string): string => `shop-${key}`;

/** The body of POST /v1/payments. The same order always gives the same body. */
export function paymentRequest(order: Order): object {
  return {
    amount_minor: ITEM.price_minor,
    currency: ITEM.currency,
    method: order.method,
    instrument: `test_${order.card}${order.method === 'upi' ? '@arkb' : ''}`,
    customer_ref: reference(order.key),
  };
}
