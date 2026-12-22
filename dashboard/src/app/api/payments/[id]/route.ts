import { engine } from '@/lib/backend';

export const dynamic = 'force-dynamic';

export async function GET(
  _req: Request,
  { params }: { params: Promise<{ id: string }> },
): Promise<Response> {
  const { id } = await params;
  return engine(`/internal/payments/${encodeURIComponent(id)}`);
}
