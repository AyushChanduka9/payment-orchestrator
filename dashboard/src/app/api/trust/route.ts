import { engine } from '@/lib/backend';

export const dynamic = 'force-dynamic';

export function GET(): Promise<Response> {
  return engine('/v1/routing/refusals');
}
