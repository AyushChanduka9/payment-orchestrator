import { pay } from '@/lib/backend';
import { parseOrder, paymentRequest } from '@/lib/shop';

/** `{"key", "card", "method"}`. Sending the same key again never makes a second payment. */
export async function POST(req: Request): Promise<Response> {
  const order = parseOrder(await req.json().catch(() => null));
  if (order === null) {
    return Response.json({ error: { message: 'that is not a valid order' } }, { status: 400 });
  }
  return pay(order.key, paymentRequest(order));
}
