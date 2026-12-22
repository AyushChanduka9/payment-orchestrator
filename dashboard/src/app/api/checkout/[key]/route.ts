import { engine, simulator } from '@/lib/backend';
import type { Charge, Checkout } from '@/lib/checkout';
import { isKey, reference } from '@/lib/shop';
import type { PaymentRow, Story } from '@/lib/types';

export const dynamic = 'force-dynamic';

/**
 * Both sides of one order: the engine's story and the gateways' own records. Found by the order's
 * key, so the page can watch while the payment request itself is still waiting for its answer.
 */
export async function GET(
  _req: Request,
  { params }: { params: Promise<{ key: string }> },
): Promise<Response> {
  const { key } = await params;
  if (!isKey(key)) {
    return Response.json({ error: { message: 'no such order' } }, { status: 404 });
  }
  const ref = encodeURIComponent(reference(key));
  const [found, real] = await Promise.all([
    engine(`/internal/payments?limit=1&query=${ref}`),
    simulator(`/sim/charges?reference=${ref}`),
  ]);
  if (!found.ok) return found;
  if (!real.ok) return real;
  const { payments } = (await found.json()) as { payments: PaymentRow[] };
  const { charges } = (await real.json()) as { charges: Charge[] };
  const id = payments[0]?.id;
  let story: Story | null = null;
  if (id !== undefined) {
    const res = await engine(`/internal/payments/${encodeURIComponent(id)}`);
    if (!res.ok) return res;
    story = (await res.json()) as Story;
  }
  return Response.json({ story, charges } satisfies Checkout);
}
