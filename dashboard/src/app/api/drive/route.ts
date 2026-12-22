import { simulator } from '@/lib/backend';

export const dynamic = 'force-dynamic';

export function GET(): Promise<Response> {
  return simulator('/sim/drive');
}

/** `{"start": "<scenario>"}` or `{"stop": true}` */
export async function POST(req: Request): Promise<Response> {
  const body = (await req.json().catch(() => null)) as { start?: unknown; stop?: unknown } | null;
  if (typeof body?.start === 'string') {
    return simulator(`/sim/drive/${encodeURIComponent(body.start)}/start`, 'POST');
  }
  if (body?.stop === true) return simulator('/sim/drive/stop', 'POST');
  return Response.json({ error: { message: 'send start or stop' } }, { status: 400 });
}
