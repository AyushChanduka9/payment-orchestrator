import { engine } from '@/lib/backend';

export const dynamic = 'force-dynamic';

export function GET(): Promise<Response> {
  return engine('/internal/exceptions');
}
