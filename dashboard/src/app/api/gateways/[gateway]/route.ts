import { engine } from '@/lib/backend';

export async function PUT(
  req: Request,
  { params }: { params: Promise<{ gateway: string }> },
): Promise<Response> {
  const { gateway } = await params;
  return engine(`/v1/gateways/${encodeURIComponent(gateway)}`, 'PUT', await req.text());
}
