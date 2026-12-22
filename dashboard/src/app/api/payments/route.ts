import { engine } from '@/lib/backend';

export const dynamic = 'force-dynamic';

export function GET(req: Request): Promise<Response> {
  const asked = new URL(req.url).searchParams;
  const passed = new URLSearchParams({ limit: '50' });
  for (const name of ['query', 'state']) {
    const value = asked.get(name);
    if (value !== null && value !== '') passed.set(name, value);
  }
  return engine(`/internal/payments?${passed.toString()}`);
}
